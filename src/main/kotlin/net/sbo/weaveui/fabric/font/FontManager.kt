package net.sbo.weaveui.fabric.font

import net.minecraft.client.Minecraft
import net.minecraft.resources.Identifier
import net.sbo.weaveui.core.Log
import net.sbo.weaveui.core.css.FontFace
import net.sbo.weaveui.core.layout.FontMetrics
import net.sbo.weaveui.core.layout.TextMeasurer
import net.sbo.weaveui.core.layout.TextStyle
import kotlin.math.roundToInt

/**
 * Resolves `font-family` / `font-weight` / `font-style` to a font and measures text.
 *
 * Built in: `inter` (default, bundled, OFL) and `minecraft` (vanilla font; alias `monospace`).
 * Mods add fonts with [register] or with `@font-face` in a stylesheet. Characters missing in a TTF fall back to the
 * Minecraft font.
 * Text is laid out at the exact physical pixel size (`font-size × GUI scale`), so it stays sharp.
 */
object FontManager : TextMeasurer {

    /** One face of a family, for the weights [min]..[max] (a single weight unless it is a variable font). */
    private data class Face(val min: Int, val max: Int, val italic: Boolean)

    private class Family(val faces: MutableMap<Face, String> = LinkedHashMap())

    private val families = HashMap<String, Family>()
    private val loaded = HashMap<String, TrueTypeFont?>()

    /** Registers a TTF/OTF resource (`"mymod:fonts/x.ttf"`) as [family] with the given weight/style. */
    fun register(family: String, weight: Int, italic: Boolean, location: String) = register(family, weight, weight, italic, location)

    /** Like [register] for a weight range (`font-weight: 100 900` of a variable font; drawn at its default weight). */
    fun register(family: String, minWeight: Int, maxWeight: Int, italic: Boolean, location: String) {
        val faces = families.getOrPut(family.lowercase()) { Family() }.faces
        val face = Face(minWeight, maxWeight, italic)
        if (faces[face] == location) return
        faces[face] = location
        widthCache.clear()
        fontCache.clear()
        forgetLastStyle()
    }

    /** Font files outside the resources start with this prefix in their location. */
    private const val FILE = "file:"

    /** Files above this size are not loaded. */
    const val MAX_FILE_BYTES = 16L * 1024 * 1024

    /** Weights from here on are bold. */
    private const val BOLD = 600

    /**
     * Registers a TTF/OTF file on disk as [family] for the given weights and both styles, for fonts users drop into a folder.
     * Registering the same path again after the file changed loads it again. The old face stays open for text laid out with it.
     */
    @JvmOverloads
    fun registerFile(family: String, path: java.nio.file.Path, minWeight: Int = 1, maxWeight: Int = 1000) {
        val location = FILE + path.toAbsolutePath().normalize()
        forget(location)
        if (location in families[family.lowercase()]?.faces?.values.orEmpty()) unregister(family)
        register(family, minWeight, maxWeight, false, location)
    }

    /**
     * Forgets [family]. Text that used it falls back to the default font on its next layout.
     * Its faces stay open, text laid out before may still draw with them.
     */
    fun unregister(family: String) {
        val removed = families.remove(family.lowercase()) ?: return
        removed.faces.values.forEach(::forget)
        widthCache.clear()
        fontCache.clear()
        forgetLastStyle()
    }

    private fun forget(location: String) = FACES.forEach { loaded.remove(location + it) }

    /**
     * `@font-face` rules of a stylesheet. Like [register] they are global (fonts are resources, shared by every
     * screen); a later rule for the same family, weight and style replaces the earlier one (e.g. after a hot reload).
     */
    override fun fontFaces(faces: List<FontFace>) {
        for (f in faces) {
            val location = f.sources.firstOrNull { src ->
                val id = Identifier.tryParse(src)
                id != null && Minecraft.getInstance().resourceManager.getResource(id).isPresent
            }
            if (location == null) {
                Log.warnOnce("WeaveUI: @font-face '${f.family}': none of ${f.sources} was found (expected resource locations like 'mymod:fonts/x.ttf')")
                continue
            }
            register(f.family, f.weightMin, f.weightMax, f.italic, location)
        }
    }

    /** A run of text drawn with one font: `font == null` means the Minecraft font. */
    class Segment(val text: String, val font: TrueTypeFont?)

    private const val MINECRAFT = "minecraft"

    private fun familyName(style: TextStyle): String {
        for (f in style.fontFamily) {
            if (f == MINECRAFT || f == "monospace") return MINECRAFT
            if (f in families) return f
        }
        return "inter"
    }

    private data class FontKey(val family: List<String>, val weight: Int, val italic: Boolean)

    /** [fontFor] by family, weight and style: it runs for every text drawn, `null` (the Minecraft font) is cached too. */
    private val fontCache = HashMap<FontKey, TrueTypeFont?>()

    /**
     * The last style [fontFor] / [metrics] saw and their results: the same style object is usually asked for several
     * times in a row (metrics, segments, width of one text), and comparing the reference is cheaper than hashing a key.
     */
    private var lastFontStyle: TextStyle? = null
    private var lastFont: TrueTypeFont? = null
    private var lastMetricsStyle: TextStyle? = null
    private var lastMetricsScale = 0f
    private var lastMetrics: FontMetrics? = null

    private fun forgetLastStyle() {
        lastFontStyle = null
        lastFont = null
        lastMetricsStyle = null
        lastMetrics = null
    }

    /** The TTF for [style], or `null` for the Minecraft font. */
    fun fontFor(style: TextStyle): TrueTypeFont? {
        if (style === lastFontStyle) return lastFont
        val key = FontKey(style.fontFamily, style.fontWeight, style.italic)
        val font = fontCache[key] ?: if (fontCache.containsKey(key)) null else pickFont(style).also { fontCache[key] = it }
        lastFontStyle = style
        lastFont = font
        return font
    }

    private fun pickFont(style: TextStyle): TrueTypeFont? {
        val family = families[familyName(style)] ?: return null
        // Closest weight within the same style (italic falls back to upright).
        val candidates = family.faces.entries.filter { it.key.italic == style.italic }.ifEmpty { family.faces.entries.toList() }
        val w = style.fontWeight
        val best = candidates.minByOrNull { (f, _) -> if (w < f.min) f.min - w else if (w > f.max) w - f.max else 0 } ?: return null
        return load(best.value, bold = w >= BOLD && best.key.min < BOLD, oblique = style.italic && !best.key.italic)
    }

    /** What [load] adds to a location for a face without its own file: none, bold, oblique, both. */
    private val FACES = listOf("", "#bold", "#oblique", "#bold#oblique")

    /** With [bold] or [oblique] the font has no such face, so the outlines of the plain one are changed. */
    private fun load(location: String, bold: Boolean, oblique: Boolean): TrueTypeFont? {
        val key = location + FACES[(if (bold) 1 else 0) + if (oblique) 2 else 0]
        if (loaded.containsKey(key)) return loaded[key]
        val font = if (location.startsWith(FILE)) file(location, bold, oblique) else try {
            val id = Identifier.parse(location)
            val res = Minecraft.getInstance().resourceManager.getResource(id)
            if (res.isEmpty) {
                Log.warn("WeaveUI: font '$location' not found"); null
            } else TrueTypeFont(location, res.get().open().use { it.readBytes() }, bold, oblique)
        } catch (e: Throwable) {
            Log.warn("WeaveUI: failed to load font '$location': $e")
            null
        }
        loaded[key] = font
        return font
    }

    private fun file(location: String, bold: Boolean, oblique: Boolean): TrueTypeFont? = try {
        val path = java.nio.file.Path.of(location.removePrefix(FILE))
        if (java.nio.file.Files.size(path) > MAX_FILE_BYTES) {
            Log.warn("WeaveUI: font file '$path' is larger than ${MAX_FILE_BYTES / 1024 / 1024} MB")
            null
        } else TrueTypeFont(location, java.nio.file.Files.readAllBytes(path), bold, oblique)
    } catch (e: Throwable) {
        Log.warn("WeaveUI: failed to load font file '$location': $e")
        null
    }

    /**
     * Scale of the screen being laid out / drawn right now when it has its own (`useScreenScale`), set by
     * [net.sbo.weaveui.fabric.WeaveUIScreen] around its frame and input handling. Render thread only.
     */
    @Volatile
    var activeScale: Float? = null

    /** Physical pixels per CSS px: the active screen's own scale, else Minecraft's GUI scale. */
    fun guiScale(): Float = activeScale ?: Minecraft.getInstance().window.guiScale.toFloat().coerceAtLeast(1f)

    /** Physical pixel size used to rasterize [style]. */
    fun pixelSize(style: TextStyle): Int = (style.fontSize * guiScale()).roundToInt().coerceAtLeast(1)

    /** Splits [text] into runs of the style's font and Minecraft-font fallbacks for missing glyphs. */
    private data class SegmentKey(val text: String, val font: TrueTypeFont)

    /** Splits of recently drawn texts (the font's glyph coverage doesn't change). */
    private val segmentCache = object : LinkedHashMap<SegmentKey, List<Segment>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SegmentKey, List<Segment>>?) = size > 2048
    }

    fun segments(text: String, style: TextStyle): List<Segment> {
        val font = fontFor(style) ?: return listOf(Segment(text, null))
        return segmentCache.getOrPut(SegmentKey(text, font)) { split(text, font) }
    }

    /**
     * Servers put their icons on private use characters of the Minecraft font through a resource pack. Inter and many text fonts
     * have glyphs of their own there, so the bundled font and font files leave these characters to Minecraft.
     * A font a mod registers from its resources keeps them, it may be an icon font.
     */
    private fun covers(font: TrueTypeFont, cp: Int) = font.hasGlyph(cp) &&
        (Character.getType(cp) != Character.PRIVATE_USE.toInt() || !font.name.startsWith("weaveui:") && !font.name.startsWith(FILE))

    private fun split(text: String, font: TrueTypeFont): List<Segment> {
        val out = ArrayList<Segment>()
        val sb = StringBuilder()
        var current: TrueTypeFont? = font
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val f = if (cp == ' '.code || covers(font, cp)) font else null
            if (f !== current && sb.isNotEmpty()) {
                out += Segment(sb.toString(), current); sb.clear()
            }
            current = f
            sb.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        if (sb.isNotEmpty()) out += Segment(sb.toString(), current)
        return out
    }

    private data class WidthKey(val text: String, val family: List<String>, val size: Float, val weight: Int, val italic: Boolean, val scale: Float, val tabular: Boolean)

    private val widthCache = object : LinkedHashMap<WidthKey, Float>(1024, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<WidthKey, Float>?) = size > 16384
    }

    override fun width(text: String, style: TextStyle): Float {
        val scale = guiScale()
        val key = WidthKey(text, style.fontFamily, style.fontSize, style.fontWeight, style.italic, scale, style.tabularNums)
        return widthCache.getOrPut(key) {
            var w = 0f
            for (seg in segments(text, style)) {
                w += if (seg.font == null) VanillaFont.width(seg.text, style) else ttfWidth(seg.text, seg.font, pixelSize(style), style.tabularNums) / scale
            }
            w
        }
    }

    /** Width in physical pixels. With [tabular] all digits count as wide as the widest one. */
    fun ttfWidth(text: String, font: TrueTypeFont, px: Int, tabular: Boolean): Float {
        var w = 0f
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            w += font.advance(cp, px, tabular)
            i += Character.charCount(cp)
        }
        return w
    }

    private data class MetricsKey(val font: TrueTypeFont?, val size: Float, val scale: Float)

    /** [metrics] by font, size and scale: it runs for every text laid out and drawn. */
    private val metricsCache = HashMap<MetricsKey, FontMetrics>()

    override fun metrics(style: TextStyle): FontMetrics {
        val scale = guiScale()
        lastMetrics?.let { if (style === lastMetricsStyle && scale == lastMetricsScale) return it }
        val font = fontFor(style)
        val metrics = metricsCache.getOrPut(MetricsKey(font, style.fontSize, scale)) {
            if (font == null) VanillaFont.metrics(style)
            else font.metrics(pixelSize(style)).let { m -> FontMetrics(m.ascent / scale, m.descent / scale, m.lineHeight / scale) }
        }
        lastMetricsStyle = style
        lastMetricsScale = scale
        lastMetrics = metrics
        return metrics
    }

    override var generation = 0
        private set

    fun clearCaches() {
        generation++
        widthCache.clear()
        segmentCache.clear()
        fontCache.clear()
        metricsCache.clear()
        forgetLastStyle()
        VanillaFont.clearCaches()
        GlyphAtlas.clear()
        loaded.values.forEach { it?.close() }
        loaded.clear()
    }

    // Must run after all fields above are initialised.
    init {
        register("inter", 400, false, "weaveui:fonts/inter-regular.ttf")
        register("inter", 500, false, "weaveui:fonts/inter-medium.ttf")
        register("inter", 600, false, "weaveui:fonts/inter-semibold.ttf")
        register("inter", 700, false, "weaveui:fonts/inter-bold.ttf")
        register("inter", 400, true, "weaveui:fonts/inter-italic.ttf")
        register("inter", 700, true, "weaveui:fonts/inter-bolditalic.ttf")
    }
}
