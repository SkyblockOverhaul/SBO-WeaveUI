package net.sbo.weaveui.fabric.image

import com.github.weisj.jsvg.SVGDocument
import com.github.weisj.jsvg.parser.LoaderContext
import com.github.weisj.jsvg.parser.SVGLoader
import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.Minecraft
import net.minecraft.resources.Identifier
import net.sbo.weaveui.core.Log
import net.sbo.weaveui.core.dom.ReplacedContent
import net.sbo.weaveui.core.paint.ImageFilters
import net.sbo.weaveui.core.paint.ImageOp
import java.awt.image.DataBufferInt
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.imageio.ImageIO
import kotlin.math.ceil

/**
 * Resolves `<img src>` / `background-image: url()` / `border-image-source` sources to textures.
 * - `modid:path/file.png` → the resource's texture (loaded by Minecraft's TextureManager)
 * - `modid:path/file.svg` → rasterized with JSVG at the exact on-screen pixel size (cached per size); `currentColor`
 *   in the SVG is the element's CSS `color` (see [SvgColor])
 * - `modid:path/file.gif` → decoded into composited frames (one texture each); animated GIFs play on their own clock
 * - `modid:path/file.jpg`, `.jpeg`, `.bmp`, `.tga`, `.apng`, `.webp` → decoded by [RasterDecoder] off the render thread
 * - `file:<folder>/<path>` → a file in a folder registered with [addFolder]. PNG (also APNG), JPEG, BMP, GIF, TGA and SVG.
 *   The format comes from the file content. Call [invalidate] or [invalidateFolder] when files change on disk.
 * - `data:image/svg+xml,<svg …>` or `data:image/png;base64,…` → the image itself, handy for shapes made in code
 */
object Images {
    class Entry(
        val src: String,
        override val width: Float,
        override val height: Float,
        val svg: SVGDocument?,
        val pngId: Identifier?,
        /** Decoded frames of a GIF, APNG or any file image. A still image has one frame. */
        val animation: Animation? = null,
        /** SVG source, kept only when it uses `currentColor` (it is parsed again for each color). */
        val svgSource: String? = null,
    ) : ReplacedContent

    /**
     * A raster image decoded on a background thread (decoding big images takes long enough to freeze the game). Until it is ready
     * nothing is drawn, like a loading image in a browser. Each frame is uploaded to the GPU when it is first shown,
     * so the uploads are spread over the first play. All `<img>`s showing the same animation play in sync from the moment it
     * was ready (like browsers do for one image resource). A still image is an animation with one frame.
     */
    class Animation internal constructor(private val src: String, private val pending: CompletableFuture<Frames>) {
        /** Decoded frames as native images, built off-thread; an entry becomes `null` once uploaded. */
        internal class Frames(val timing: GifDecoder.Timing, val width: Int, val height: Int, val images: Array<NativeImage?>)

        private var frames: Frames? = null
        private var textures: Array<Texture?> = emptyArray()
        private var start = -1L
        private var failed = false
        private var disposed = false
        private val serial = gifCounter++

        /** How many frames there are, or `null` while it still decodes. */
        internal val count: Int? get() = if (pending.isDone && !pending.isCompletedExceptionally) pending.join().images.size else null

        /** The pixels of a frame that was not uploaded yet, else `null`. */
        internal fun pixels(): IntArray? {
            val f = if (count == 1 && !disposed) pending.join() else return null
            val image = f.images[0] ?: return null
            return IntArray(f.width * f.height) { image.getPixel(it % f.width, it / f.width) }
        }

        fun frame(): Texture? {
            if (disposed || failed) return null
            val f = frames ?: run {
                if (!pending.isDone) return null
                try {
                    pending.join().also { frames = it; textures = arrayOfNulls(it.images.size) }
                } catch (e: Exception) {
                    failed = true
                    Log.warnOnce("WeaveUI: failed to load image '$src': ${e.cause ?: e}")
                    return null
                }
            }
            if (start < 0) start = System.nanoTime()
            val i = f.timing.frameAt((System.nanoTime() - start) / 1_000_000)
            textures[i]?.let { return it }
            val native = f.images[i] ?: return null
            f.images[i] = null // the texture owns the pixels from now on
            val id = Identifier.fromNamespaceAndPath("weaveui", "dynamic/anim_${serial}_$i")
            DynamicImageTexture.register(id, "WeaveUI image $id", native)
            return Texture(id, f.width, f.height).also { textures[i] = it }
        }

        /** Releases the uploaded textures and frees frames that were never shown (also if decoding finishes later). */
        internal fun dispose() {
            disposed = true
            textures.forEach { it?.let { t -> DynamicImageTexture.release(t.id) } }
            textures = emptyArray()
            pending.thenAccept { f -> f.images.forEachIndexed { i, img -> img?.close(); f.images[i] = null } }
        }
    }

    /** A drawable texture region: the texture and its size in texels, including [pad] transparent texels per side. */
    class Texture(val id: Identifier, val width: Int, val height: Int, val pad: Int = 0)

    /** Decodes GIFs (and warms up SVG support) off the render thread; one daemon thread is enough. */
    private val decoder: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "WeaveUI image worker").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    /**
     * Parses and draws a tiny SVG on the worker thread. The first SVG otherwise froze the render thread for ~110 ms:
     * JSVG's class loading (~80 ms for the first parse) and Java2D's setup (~30 ms for the first rasterization) are
     * one-time costs, so paying them in the background at startup leaves only the real work for the render thread.
     */
    fun warmUp() {
        decoder.execute {
            try {
                val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 16 16">
                    <defs><linearGradient id="g"><stop offset="0" stop-color="#fff"/><stop offset="1" stop-color="#000"/></linearGradient></defs>
                    <rect x="1" y="1" width="14" height="14" rx="3" fill="url(#g)" stroke="#888" stroke-width="1"/>
                    <path d="M4 8 L7 11 L12 5" fill="none" stroke="#000" stroke-width="2" stroke-linecap="round"/>
                    <circle cx="8" cy="8" r="2" opacity="0.5"/></svg>"""
                val doc = SVGLoader().load(ByteArrayInputStream(svg.toByteArray()), null, LoaderContext.createDefault()) ?: return@execute
                doc.rasterizeSvg(16, 16)
            } catch (e: Throwable) {
                Log.warn("WeaveUI: SVG warm-up failed: $e") // harmless, the first SVG just loads slower
            }
        }
    }

    private val entries = HashMap<String, Entry?>()

    /** Loaded images and cached SVG rasters / filtered textures (for the showcase's metrics). */
    internal val stats get() = Triple(entries.size, svgTextures.size, filteredTextures.size)
    private val svgTextures = LinkedHashMap<String, Texture>()
    private val coloredSvgs = LinkedHashMap<String, SVGDocument>()
    private var svgCounter = 0
    private var gifCounter = 0

    /** Metadata of [src] (natural size), or `null` if it can't be loaded. Cached. */
    fun entry(src: String): Entry? = entries.getOrPut(src) { load(src) }

    /** Prefix of sources that name a file in a registered folder: `file:<folder>/<path>`. */
    const val FILE = "file:"

    /** File name extensions WeaveUI can load from a folder (lower case, SVG included). Handy for a file picker filter. */
    val EXTENSIONS: Set<String> get() = RasterDecoder.EXTENSIONS

    /** Files bigger than this are refused, so one file can never take the game memory. */
    const val MAX_FILE_BYTES = 32L * 1024 * 1024

    private val folders = HashMap<String, java.nio.file.Path>()

    /** Changes with every [invalidate] or [invalidateFolder]. A UI can key cached views on it to repaint. */
    var revision = 0
        private set

    /**
     * Registers [dir] under [name], so `file:<name>/<path>` loads `<dir>/<path>`. Paths that leave [dir] are refused.
     * Registering the same name again replaces the folder and drops its cached images.
     */
    fun addFolder(name: String, dir: java.nio.file.Path) {
        require(name.isNotEmpty() && '/' !in name && ':' !in name) { "invalid folder name '$name'" }
        folders[name] = dir.toAbsolutePath().normalize()
        invalidateFolder(name)
    }

    /** The source string of [path] inside the folder [name]. */
    fun fileSrc(name: String, path: String) = "$FILE$name/${path.replace('\\', '/')}"

    /** Drops everything cached for [src] (metadata, frames, rasters, filtered copies), so its next use loads it again. */
    fun invalidate(src: String) {
        entries.remove(src)?.animation?.dispose()
        val svgPrefix = "$src@"
        val coloredPrefix = "$src#"
        svgTextures.keys.filter { it.startsWith(svgPrefix) || it.startsWith(coloredPrefix) }.forEach { k ->
            svgTextures.remove(k)?.let { DynamicImageTexture.release(it.id) }
        }
        coloredSvgs.keys.removeIf { it.startsWith(coloredPrefix) }
        filteredTextures.keys.filter { it.src == src }.forEach { k -> filteredTextures.remove(k)?.let { DynamicImageTexture.release(it.id) } }
        resourceCopies.remove(src)?.let { DynamicImageTexture.release(it.id) }
        pngPixels.remove(src)
        revision++
    }

    /** [invalidate] for every loaded image of the folder [name]. */
    fun invalidateFolder(name: String) {
        val prefix = "$FILE$name/"
        val loaded = HashSet<String>()
        entries.keys.filterTo(loaded) { it.startsWith(prefix) }
        svgTextures.keys.forEach { k -> if (k.startsWith(prefix)) loaded += k.substringBeforeLast('@').substringBefore('#') }
        filteredTextures.keys.forEach { k -> if (k.src.startsWith(prefix)) loaded += k.src }
        loaded.forEach(::invalidate)
        revision++
    }

    /** The file behind a `file:` source, or `null` when the folder is unknown or the path leaves it. */
    fun file(src: String): java.nio.file.Path? {
        if (!src.startsWith(FILE)) return null
        val rest = src.substring(FILE.length)
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val root = folders[rest.substring(0, slash)] ?: return null
        val path = root.resolve(rest.substring(slash + 1)).normalize()
        return path.takeIf { it.startsWith(root) && it != root }
    }

    private fun loadFile(src: String): Entry? {
        val path = file(src) ?: run {
            Log.warnOnce("WeaveUI: image '$src' is outside every registered folder")
            return null
        }
        return try {
            if (!java.nio.file.Files.isRegularFile(path)) {
                Log.warnOnce("WeaveUI: image '$src' not found ($path)")
                return null
            }
            require(java.nio.file.Files.size(path) <= MAX_FILE_BYTES) { "file larger than ${MAX_FILE_BYTES / 1024 / 1024} MB" }
            val bytes = java.nio.file.Files.readAllBytes(path)
            val name = path.fileName.toString()
            if (name.endsWith(".svg", ignoreCase = true)) svgEntry(src, bytes.toString(Charsets.UTF_8)) else rasterEntry(src, bytes, name)
        } catch (e: Exception) {
            Log.warnOnce("WeaveUI: failed to load image '$src': $e")
            null
        }
    }

    private fun svgEntry(src: String, source: String): Entry {
        val doc = parseSvg(source) ?: throw IllegalArgumentException("not a valid SVG")
        val size = doc.size()
        return Entry(src, size.width, size.height, doc, null, svgSource = source.takeIf { SvgColor.usesCurrentColor(it) })
    }

    /** Reads the size from the header and decodes the frames in the background. Without a size in the header it decodes now. */
    private fun rasterEntry(src: String, bytes: ByteArray, name: String): Entry {
        val format = RasterDecoder.sniff(bytes, name) ?: throw IllegalArgumentException("unknown image format")
        val decode = { decodeFrames(src, bytes, format) }
        val size = RasterDecoder.size(bytes, format)
        if (size == null) {
            val frames = decode()
            return Entry(src, frames.width.toFloat(), frames.height.toFloat(), null, null, Animation(src, CompletableFuture.completedFuture(frames)))
        }
        return Entry(src, size.first.toFloat(), size.second.toFloat(), null, null, Animation(src, CompletableFuture.supplyAsync(decode, decoder)))
    }

    private val inline = ArrayDeque<String>()

    /** Code can make a new source for every value, so only the last [MAX_INLINE] stay loaded. */
    private fun loadData(src: String): Entry? {
        val name = src.take(60)
        val data = DataUri.parse(src) ?: run {
            Log.warnOnce("WeaveUI: invalid image src '$name' (expected 'data:<type>[;base64],<content>')")
            return null
        }
        return try {
            val entry = if (data.type == "image/svg+xml") svgEntry(src, data.bytes.toString(Charsets.UTF_8)) else rasterEntry(src, data.bytes, "")
            inline += src
            if (inline.size > MAX_INLINE) invalidate(inline.removeFirst())
            entry
        } catch (e: Exception) {
            Log.warnOnce("WeaveUI: failed to load image '$name': $e")
            null
        }
    }

    private const val MAX_INLINE = 128

    private fun load(src: String): Entry? {
        if (src.startsWith(FILE)) return loadFile(src)
        if (src.startsWith(DataUri.PREFIX)) return loadData(src)
        val id = Identifier.tryParse(src) ?: run {
            Log.warnOnce("WeaveUI: invalid image src '$src' (expected 'modid:path/file.png', '.svg' or '.gif')")
            return null
        }
        val resource = Minecraft.getInstance().resourceManager.getResource(id)
        if (resource.isEmpty) {
            Log.warnOnce("WeaveUI: image '$src' not found (looked for assets/${id.namespace}/${id.path})")
            return null
        }
        return try {
            if (id.path.endsWith(".svg", ignoreCase = true)) {
                svgEntry(src, resource.get().open().use { it.readAllBytes() }.toString(Charsets.UTF_8))
            } else if (!id.path.endsWith(".png", ignoreCase = true)) {
                // GIF, APNG, JPEG, BMP and TGA: only the header is read here (the natural size for layout); the frames are decoded in the background.
                rasterEntry(src, resource.get().open().use { it.readAllBytes() }, id.path)
            } else {
                // Read the PNG header for the natural size; the texture itself is loaded lazily by the TextureManager.
                val (w, h) = resource.get().open().use { pngSize(DataInputStream(it)) }
                Entry(src, w.toFloat(), h.toFloat(), null, id)
            }
        } catch (e: Exception) {
            Log.warnOnce("WeaveUI: failed to load image '$src': $e")
            null
        }
    }

    /** Decodes an image and copies its frames into native images (no GPU work, so it can run on any thread). */
    private fun decodeFrames(src: String, bytes: ByteArray, format: RasterDecoder.Format): Animation.Frames {
        val decoded = RasterDecoder.decode(bytes, format) { kept ->
            Log.warnOnce("WeaveUI: image '$src' is too large, only its first $kept frames are shown")
        }
        val w = decoded.width
        val h = decoded.height
        val images = arrayOfNulls<NativeImage>(decoded.frames.size)
        try {
            decoded.frames.forEachIndexed { i, argb ->
                val native = NativeImage(w, h, false)
                images[i] = native
                for (y in 0 until h) for (x in 0 until w) native.setPixel(x, y, argb[y * w + x])
            }
        } catch (e: Throwable) {
            images.forEach { it?.close() }
            throw e
        }
        return Animation.Frames(decoded.timing, w, h, images)
    }

    private fun pngSize(input: DataInputStream): Pair<Int, Int> {
        val sig = ByteArray(8)
        input.readFully(sig)
        require(sig[1] == 'P'.code.toByte() && sig[2] == 'N'.code.toByte() && sig[3] == 'G'.code.toByte()) { "not a PNG file" }
        input.readInt() // IHDR length
        input.readInt() // "IHDR"
        return input.readInt() to input.readInt()
    }

    private fun parseSvg(source: String): SVGDocument? =
        SVGLoader().load(ByteArrayInputStream(source.toByteArray()), null, LoaderContext.createDefault())

    /** The document of [entry] with `currentColor` = [color] (only for SVGs that use it). Cached. */
    private fun coloredSvg(entry: Entry, source: String, color: Int): SVGDocument? {
        val key = "${entry.src}#${Integer.toHexString(color)}"
        coloredSvgs[key]?.let { return it }
        val doc = try {
            parseSvg(SvgColor.withCurrentColor(source, color))
        } catch (e: Exception) {
            Log.warnOnce("WeaveUI: failed to load image '${entry.src}': $e"); null
        } ?: return null
        coloredSvgs[key] = doc
        if (coloredSvgs.size > 64) coloredSvgs.remove(coloredSvgs.keys.first())
        return doc
    }

    private val resourceCopies = HashMap<String, Texture>()

    /**
     * Like [texture], but always a texture WeaveUI uploaded itself ([DynamicImageTexture]), so it can be sampled linearly
     * and drawn as many quads in one batch. Resource PNGs are read once more into an own copy (cached per source).
     */
    fun ownTexture(entry: Entry, pixelWidth: Int, pixelHeight: Int, color: Int): Texture? {
        val png = entry.pngId ?: return texture(entry, pixelWidth, pixelHeight, color)
        resourceCopies[entry.src]?.let { return it }
        val px = pngPixels(png) ?: return null
        val tex = upload(px.argb, px.width, px.height, "copy_${copyCounter++}", "WeaveUI image copy")
        resourceCopies[entry.src] = tex
        return tex
    }

    private var copyCounter = 0

    /** Texture to draw [entry] at [pixelWidth]×[pixelHeight] physical pixels; [color] is `currentColor` for SVGs. */
    fun texture(entry: Entry, pixelWidth: Int, pixelHeight: Int, color: Int): Texture? {
        entry.pngId?.let { return Texture(it, entry.width.toInt(), entry.height.toInt()) }
        entry.animation?.let { return it.frame() }
        val plain = entry.svg ?: return null
        val w = pixelWidth.coerceIn(1, 4096)
        val h = pixelHeight.coerceIn(1, 4096)
        val source = entry.svgSource
        val key = if (source == null) "${entry.src}@${w}x$h" else "${entry.src}#${Integer.toHexString(color)}@${w}x$h"
        svgTextures[key]?.let { return it }
        val svg = if (source == null) plain else coloredSvg(entry, source, color) ?: return null
        val tex = rasterize(svg, w, h) ?: return null
        svgTextures[key] = tex
        // Keep the cache bounded; release the oldest textures.
        while (svgTextures.size > 128) {
            val oldest = svgTextures.keys.first()
            svgTextures.remove(oldest)?.let { DynamicImageTexture.release(it.id) }
        }
        return tex
    }

    private fun rasterize(svg: SVGDocument, w: Int, h: Int): Texture? = try {
        upload(rasterizeArgb(svg, w, h), w, h, "svg_${svgCounter++}", "WeaveUI SVG")
    } catch (e: Exception) {
        Log.warnOnce("WeaveUI: failed to rasterize SVG: $e")
        null
    }

    private fun rasterizeArgb(svg: SVGDocument, w: Int, h: Int): IntArray {
        val img = svg.rasterizeSvg(w, h)
        return (img.raster.dataBuffer as DataBufferInt).data // TYPE_INT_ARGB: one int per pixel, row by row
    }

    private fun upload(argb: IntArray, w: Int, h: Int, name: String, label: String, pad: Int = 0): Texture {
        val native = NativeImage(w, h, false)
        for (y in 0 until h) for (x in 0 until w) native.setPixel(x, y, argb[y * w + x])
        val id = Identifier.fromNamespaceAndPath("weaveui", "dynamic/$name")
        DynamicImageTexture.register(id, "$label $id", native)
        return Texture(id, w, h, pad)
    }

    // ---- filter ------------------------------------------------------------------------------------------------

    private data class FilterKey(val src: String, val w: Int, val h: Int, val color: Int, val ops: List<ImageOp>, val pxPerGui: Float)

    private class Pixels(val argb: IntArray, val width: Int, val height: Int)

    private val filteredTextures = LinkedHashMap<FilterKey, Texture>()
    private val pngPixels = LinkedHashMap<String, Pixels>()
    private var filterCounter = 0

    /**
     * [entry] with CSS `filter` operations applied to its pixels, drawn at [pixelWidth]x[pixelHeight] physical pixels.
     * Color-only filters on PNGs keep the natural size (pixel art stays crisp); blurs and silhouettes work at the
     * on-screen size (PNGs are scaled up nearest-neighbour first). Images with several frames are not filtered (`null`).
     */
    fun filtered(entry: Entry, pixelWidth: Int, pixelHeight: Int, color: Int, ops: List<ImageOp>): Texture? {
        if (entry.animation != null && entry.animation.count != 1) return null
        val natural = entry.svg == null && !ImageFilters.needsResolution(ops)
        val step = if (natural) 1 else blurStep(ops)
        val w = if (natural) entry.width.toInt() else (pixelWidth / step).coerceIn(1, 2048)
        val h = if (natural) entry.height.toInt() else (pixelHeight / step).coerceIn(1, 2048)
        val pxPerGui = guiScale() * w / pixelWidth.coerceAtLeast(1)
        val key = FilterKey(entry.src, w, h, if (entry.svgSource != null) color else 0, ops, pxPerGui)
        filteredTextures[key]?.let { return it }
        val src = try {
            if (entry.svg == null) {
                val png = (if (entry.pngId != null) pngPixels(entry.pngId) else stillPixels(entry)) ?: return null
                if (png.width == w && png.height == h) png.argb else IntArray(w * h) { i ->
                    png.argb[(i / w * png.height / h) * png.width + (i % w * png.width / w)]
                }
            } else {
                val plain = entry.svg ?: return null
                val source = entry.svgSource
                rasterizeArgb(if (source == null) plain else coloredSvg(entry, source, color) ?: return null, w, h)
            }
        } catch (e: Exception) {
            Log.warnOnce("WeaveUI: failed to filter image '${entry.src}': $e")
            return null
        }
        val result = ImageFilters.apply(src, w, h, ops, pxPerGui)
        val tex = upload(result.argb, result.width, result.height, "filtered_${filterCounter++}", "WeaveUI filtered image", result.pad)
        filteredTextures[key] = tex
        while (filteredTextures.size > 64) {
            val oldest = filteredTextures.keys.first()
            filteredTextures.remove(oldest)?.let { DynamicImageTexture.release(it.id) }
        }
        return tex
    }

    /** A wide blur leaves no fine detail, so it works on a smaller copy. That is many times faster and looks the same. */
    private fun blurStep(ops: List<ImageOp>): Int {
        val sigma = ops.maxOf { if (it is ImageOp.Blur) it.sigma else 0f } * guiScale()
        return (sigma / 3f).toInt().coerceIn(1, 16)
    }

    /** The pixels of a decoded image with a single frame, like a picture from a folder. */
    private fun stillPixels(entry: Entry): Pixels? {
        val src = entry.src
        pngPixels[src]?.let { return it }
        entry.animation?.pixels()?.let { return remember(src, Pixels(it, entry.width.toInt(), entry.height.toInt())) }
        val file = file(src)
        val bytes = if (file != null) java.nio.file.Files.readAllBytes(file)
            else Identifier.tryParse(src)?.let { Minecraft.getInstance().resourceManager.getResource(it).orElse(null) }?.open()?.use { it.readAllBytes() } ?: return null
        val image = RasterDecoder.sniff(bytes, src)?.let { RasterDecoder.decode(bytes, it) {} } ?: return null
        return remember(src, Pixels(image.frames[0], image.width, image.height))
    }

    private fun remember(src: String, px: Pixels): Pixels {
        pngPixels[src] = px
        if (pngPixels.size > 8) pngPixels.remove(pngPixels.keys.first())
        return px
    }

    /** Decoded PNG pixels (a few, for filters whose values animate). */
    private fun pngPixels(id: Identifier): Pixels? {
        pngPixels[id.toString()]?.let { return it }
        val resource = Minecraft.getInstance().resourceManager.getResource(id)
        if (resource.isEmpty) return null
        val img = resource.get().open().use { ImageIO.read(it) } ?: return null
        val px = Pixels(img.getRGB(0, 0, img.width, img.height, null, 0, img.width), img.width, img.height)
        pngPixels[id.toString()] = px
        if (pngPixels.size > 8) pngPixels.remove(pngPixels.keys.first())
        return px
    }

    fun guiScale(): Float = net.sbo.weaveui.fabric.font.FontManager.guiScale()

    fun physical(gui: Float) = ceil(gui * guiScale()).toInt()

    /** Drops cached metadata (e.g. after a resource reload). */
    fun clear() {
        entries.values.forEach { e -> e?.animation?.dispose() }
        entries.clear()
        svgTextures.values.forEach { DynamicImageTexture.release(it.id) }
        svgTextures.clear()
        coloredSvgs.clear()
        filteredTextures.values.forEach { DynamicImageTexture.release(it.id) }
        filteredTextures.clear()
        pngPixels.clear()
        resourceCopies.values.forEach { DynamicImageTexture.release(it.id) }
        resourceCopies.clear()
        revision++
    }
}
