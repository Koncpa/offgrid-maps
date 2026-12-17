package cz.offgrid.maps.data.map

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlin.math.*

/**
 * Tile-based contour generator and offline cache (`10 m` minor and `50 m` major index contours)
 * operating on the same Web Mercator tile pyramid principle as vector map tiles:
 * - Each `z=12` tile (`tile_12_{x}_{y}.features`) is stored independently in watch flash storage
 *   (`filesDir/contour_tiles/`), so downloaded regions never overwrite one another.
 * - On camera movement (`ensureViewportContours`), tiles for the visible viewport are loaded from cache
 *   (and missing tiles are generated and cached when network access is permitted).
 * - When downloading an offline map region (`downloadContoursForArea`), the entire 3x3 tile grid (~30x20 km) is pre-cached.
 * - Catalog regions ship pre-built tiles for the whole region (`importTilePackage`), so the watch
 *   does not need to decode DEM images at all for them.
 */
object ContourTileManager {

    private const val TILES_DIR_NAME = "contour_tiles"
    private const val TILE_ZOOM = 12
    private const val MAX_MEMORY_TILES = 12

    // z=12 tiles already pre-bundled in the APK (assets/jmk_contours.geojson for Oslavany / Ivančice / Zbýšov)
    internal val BUNDLED_JMK_TILES = setOf(
        "2233_1403", "2234_1403",
        "2233_1404", "2234_1404"
    )

    private val scope = CoroutineScope(Dispatchers.IO)
    private val memoryTileCache: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
                return size > MAX_MEMORY_TILES
            }
        }
    )
    @Volatile
    private var lastViewportKey: String = ""
    @Volatile
    private var activeViewportJob: Job? = null

    /** Releases in-memory GeoJSON tile strings under OS memory pressure (disk cache remains intact). */
    fun clearMemoryCache() {
        memoryTileCache.clear()
    }

    private val _customContoursGeoJson = MutableStateFlow<String?>(null)
    val customContoursGeoJson: StateFlow<String?> = _customContoursGeoJson.asStateFlow()

    internal data class TileWindow(
        val minTx: Int,
        val maxTx: Int,
        val minTy: Int,
        val maxTy: Int
    ) {
        val tileCount: Int get() = (maxTx - minTx + 1) * (maxTy - minTy + 1)
    }

    /**
     * Loads contour lines for the current camera viewport from the local tile cache (and when network
     * is enabled, fetches, generates, and permanently caches any missing tiles).
     * Loads only the 1–4 nearest z=12 tiles around the viewport instead of a fixed 3x3 (9-tile) grid,
     * cutting native MapLibre geojson-vt contour memory by ~55–85%.
     */
    fun ensureViewportContours(
        context: Context,
        centerLat: Double,
        centerLon: Double,
        zoom: Double,
        allowNetworkFetch: Boolean
    ) {
        // Style contour layers start at minzoom 12; avoid decoding heavy GeoJSON at overview zooms
        if (zoom < 11.8) return

        val window = computeContourTileWindow(centerLat, centerLon, zoom)
        val viewportKey = "${window.minTx}_${window.maxTx}_${window.minTy}_${window.maxTy}_$allowNetworkFetch"
        if (viewportKey == lastViewportKey) return
        lastViewportKey = viewportKey

        activeViewportJob?.cancel()
        activeViewportJob = scope.launch {
            updateActiveViewportTiles(
                context = context,
                minTx = window.minTx,
                maxTx = window.maxTx,
                minTy = window.minTy,
                maxTy = window.maxTy,
                allowNetworkFetch = allowNetworkFetch
            )
        }
    }

    internal fun computeContourTileWindow(
        centerLat: Double,
        centerLon: Double,
        zoom: Double
    ): TileWindow {
        val maxTile = (1 shl TILE_ZOOM) - 1
        val fx = lonToTileXDouble(centerLon, TILE_ZOOM).coerceIn(0.0, maxTile.toDouble() + 0.999999)
        val fy = latToTileYDouble(centerLat, TILE_ZOOM).coerceIn(0.0, maxTile.toDouble() + 0.999999)
        val tx = floor(fx).toInt().coerceIn(0, maxTile)
        val ty = floor(fy).toInt().coerceIn(0, maxTile)
        val fracX = fx - tx
        val fracY = fy - ty

        // Wider margin at z12 overview, tighter margin at z13+ hiking zoom so only visible neighbor tiles load
        val edgeMargin = if (zoom < 12.6) 0.38 else 0.26
        val minTx = if (fracX < edgeMargin) (tx - 1).coerceAtLeast(0) else tx
        val maxTx = if (fracX > 1.0 - edgeMargin) (tx + 1).coerceAtMost(maxTile) else tx
        val minTy = if (fracY < edgeMargin) (ty - 1).coerceAtLeast(0) else ty
        val maxTy = if (fracY > 1.0 - edgeMargin) (ty + 1).coerceAtMost(maxTile) else ty
        return TileWindow(minTx = minTx, maxTx = maxTx, minTy = minTy, maxTy = maxTy)
    }

    /**
     * Downloads and permanently caches contour lines (3x3 grid of z=12 tiles, ~30x20 km)
     * for a newly downloaded offline region around [centerLat], [centerLon].
     */
    fun downloadContoursForArea(context: Context, centerLat: Double, centerLon: Double) {
        scope.launch {
            val centerTx = lonToTileX(centerLon, TILE_ZOOM)
            val centerTy = latToTileY(centerLat, TILE_ZOOM)
            lastViewportKey = "" // Force refresh after download
            updateActiveViewportTiles(
                context = context,
                minTx = centerTx - 1,
                maxTx = centerTx + 1,
                minTy = centerTy - 1,
                maxTy = centerTy + 1,
                allowNetworkFetch = true
            )
        }
    }

    /**
     * Loads offline contour tiles around the specified startup location.
     */
    fun loadCachedCustomContours(
        context: Context,
        centerLat: Double = OfflineRegionHelper.DEFAULT_FALLBACK_LAT,
        centerLon: Double = OfflineRegionHelper.DEFAULT_FALLBACK_LON
    ) {
        ensureViewportContours(
            context = context,
            centerLat = centerLat,
            centerLon = centerLon,
            zoom = 13.0,
            allowNetworkFetch = false
        )
    }

    /**
     * Imports a pre-built regional contour package (`contours_z12.tiles.gz` from the map data repository).
     *
     * Format: one tile per line, `12/{x}/{y}<TAB>{comma-joined GeoJSON features}`.
     * The stream is processed line by line, so peak memory stays at a single tile (~100 KB)
     * even for packages with hundreds of tiles. Tiles land in the same cache that
     * [ensureViewportContours] reads, so they are rendered offline without further work.
     *
     * @return number of imported tiles
     */
    fun importTilePackage(context: Context, gzipStream: InputStream): Int {
        val tilesDir = File(context.filesDir, TILES_DIR_NAME).apply {
            if (!exists()) mkdirs()
        }
        return importTilePackageToDir(tilesDir, gzipStream)
    }

    internal const val MAX_CONTOUR_PACKAGE_BYTES = 64L * 1024L * 1024L

    private class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long
    ) : InputStream() {
        private var bytesRead = 0L

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0 && ++bytesRead > maxBytes) {
                throw IllegalStateException("Decompressed contour package exceeded $maxBytes bytes")
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) {
                bytesRead += n
                if (bytesRead > maxBytes) {
                    throw IllegalStateException("Decompressed contour package exceeded $maxBytes bytes")
                }
            }
            return n
        }

        override fun close() = delegate.close()
    }

    internal fun importTilePackageToDir(
        tilesDir: File,
        gzipStream: InputStream,
        maxDecompressedBytes: Long = MAX_CONTOUR_PACKAGE_BYTES
    ): Int {
        if (!tilesDir.exists()) tilesDir.mkdirs()
        var imported = 0
        try {
            BoundedInputStream(GZIPInputStream(gzipStream), maxDecompressedBytes)
                .bufferedReader(Charsets.UTF_8)
                .useLines { lines ->
                    for (line in lines) {
                        val tab = line.indexOf('\t')
                        if (tab <= 0) continue
                        val parts = line.substring(0, tab).split('/')
                        if (parts.size != 3) continue
                        val z = parts[0].toIntOrNull() ?: continue
                        val x = parts[1].toIntOrNull() ?: continue
                        val y = parts[2].toIntOrNull() ?: continue
                        if (z !in 0..22) continue
                        val maxCoord = (1 shl z) - 1
                        if (x !in 0..maxCoord || y !in 0..maxCoord) continue

                        val key = "${z}_${x}_${y}"
                        File(tilesDir, "tile_$key.features").writeText(line.substring(tab + 1))
                        memoryTileCache.remove(key)
                        imported++
                    }
                }
        } catch (_: IllegalStateException) {
            // Decompressed byte cap exceeded (GZIP bomb guard) — abort safely
        }
        lastViewportKey = "" // Force the next camera idle to reload tiles from disk
        return imported
    }

    internal fun updateActiveViewportTiles(
        context: Context,
        minTx: Int,
        maxTx: Int,
        minTy: Int,
        maxTy: Int,
        allowNetworkFetch: Boolean
    ) {
        val tilesDir = File(context.filesDir, TILES_DIR_NAME).apply {
            if (!exists()) mkdirs()
        }

        val combinedFeatures = StringBuilder()
        var first = true

        for (tx in minTx..maxTx) {
            for (ty in minTy..maxTy) {
                val tileKey = "${tx}_${ty}"
                // Skip tiles that are already bundled in assets/jmk_contours.geojson
                if (BUNDLED_JMK_TILES.contains(tileKey)) continue

                val tileFeatures = getOrFetchTileFeatures(tilesDir, TILE_ZOOM, tx, ty, allowNetworkFetch)
                if (tileFeatures.isNotEmpty()) {
                    if (!first) combinedFeatures.append(",")
                    combinedFeatures.append(tileFeatures)
                    first = false
                }
            }
        }

        val geoJson = """{"type":"FeatureCollection","features":[$combinedFeatures]}"""
        _customContoursGeoJson.value = geoJson
    }

    private fun getOrFetchTileFeatures(
        tilesDir: File,
        z: Int,
        tx: Int,
        ty: Int,
        allowNetworkFetch: Boolean
    ): String {
        val key = "${z}_${tx}_${ty}"
        memoryTileCache[key]?.let { return it }

        val diskFile = File(tilesDir, "tile_$key.features")
        if (diskFile.exists() && diskFile.length() > 2L) {
            try {
                val cached = diskFile.readText()
                memoryTileCache[key] = cached
                return cached
            } catch (_: Exception) {
            }
        }

        if (!allowNetworkFetch) return ""

        return try {
            val generated = fetchAndGenerateTileContours(z, tx, ty)
            if (generated.isNotEmpty()) {
                diskFile.writeText(generated)
                memoryTileCache[key] = generated
            }
            generated
        } catch (_: Exception) {
            ""
        }
    }

    internal const val MAX_TERRARIUM_PNG_BYTES = 2 * 1024 * 1024

    internal fun readBoundedBytes(input: InputStream, maxBytes: Int = MAX_TERRARIUM_PNG_BYTES): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            if (n > 0) out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun fetchAndGenerateTileContours(z: Int, tx: Int, ty: Int): String {
        val conn = OfflineRegionHelper.openConnectionWithSafeRedirects(
            initialUrl = "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/$z/$tx/$ty.png",
            connectTimeoutMs = 6000,
            readTimeoutMs = 6000
        ) ?: return ""
        val bytes = try {
            if (conn.responseCode !in 200..299) return ""
            conn.inputStream.use { readBoundedBytes(it, MAX_TERRARIUM_PNG_BYTES) } ?: return ""
        } finally {
            conn.disconnect()
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return ""
        val w = bmp.width
        val h = bmp.height
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        bmp.recycle()

        val elev = FloatArray(w * h)
        for (i in pixels.indices) {
            val px = pixels[i]
            val r = Color.red(px)
            val g = Color.green(px)
            val b = Color.blue(px)
            elev[i] = (r * 256f + g + b / 256f) - 32768f
        }

        return generateContoursFromElevationGrid(z, tx, ty, w, h, elev)
    }

    /**
     * Generates GeoJSON `MultiLineString` contour features (`10 m` minor, `50 m` major)
     * from a decoded elevation grid using Marching Squares across `10 m..8900 m` MSL
     * (supporting coastal cliffs as well as high Alps, Rockies, Andes, and Himalayas).
     */
    internal fun generateContoursFromElevationGrid(
        z: Int,
        tx: Int,
        ty: Int,
        w: Int,
        h: Int,
        elev: FloatArray
    ): String {
        if (elev.size < w * h || w <= 4 || h <= 4) return ""
        var minEle = 9000f
        var maxEle = -500f
        for (i in 0 until w * h) {
            val e = elev[i]
            if (e < minEle) minEle = e
            if (e > maxEle) maxEle = e
        }

        val step = 4
        val startLevel = (floor(minEle / 10f).toInt() * 10).coerceAtLeast(10)
        val endLevel = (ceil(maxEle / 10f).toInt() * 10).coerceAtMost(8900)
        if (endLevel < startLevel) return ""

        val featuresList = mutableListOf<String>()
        for (level in startLevel..endLevel step 10) {
            val lvlF = level.toFloat()
            val segments = StringBuilder()
            var segCount = 0

            var y = 0
            while (y < h - step) {
                var x = 0
                while (x < w - step) {
                    val v0 = elev[y * w + x]
                    val v1 = elev[y * w + (x + step)]
                    val v2 = elev[(y + step) * w + (x + step)]
                    val v3 = elev[(y + step) * w + x]

                    var idx = 0
                    if (v0 >= lvlF) idx = idx or 1
                    if (v1 >= lvlF) idx = idx or 2
                    if (v2 >= lvlF) idx = idx or 4
                    if (v3 >= lvlF) idx = idx or 8

                    if (idx != 0 && idx != 15) {
                        val pTop = interpCoord(z, tx, ty, x, y, v0, x + step, y, v1, lvlF)
                        val pRight = interpCoord(z, tx, ty, x + step, y, v1, x + step, y + step, v2, lvlF)
                        val pBottom = interpCoord(z, tx, ty, x, y + step, v3, x + step, y + step, v2, lvlF)
                        val pLeft = interpCoord(z, tx, ty, x, y, v0, x, y + step, v3, lvlF)

                        val pair = when (idx) {
                            1, 14 -> "[$pLeft,$pTop]"
                            2, 13 -> "[$pTop,$pRight]"
                            4, 11 -> "[$pRight,$pBottom]"
                            8, 7 -> "[$pBottom,$pLeft]"
                            3, 12 -> "[$pLeft,$pRight]"
                            6, 9 -> "[$pTop,$pBottom]"
                            else -> null
                        }
                        if (pair != null) {
                            if (segCount > 0) segments.append(",")
                            segments.append(pair)
                            segCount++
                        }
                    }
                    x += step
                }
                y += step
            }

            if (segCount > 0) {
                val major = if (level % 50 == 0) 1 else 0
                featuresList.add(
                    """{"type":"Feature","properties":{"ele":$level,"major":$major},"geometry":{"type":"MultiLineString","coordinates":[$segments]}}"""
                )
            }
        }
        return featuresList.joinToString(",")
    }

    private fun interpCoord(
        z: Int, tx: Int, ty: Int,
        xa: Int, ya: Int, va: Float,
        xb: Int, yb: Int, vb: Float,
        level: Float
    ): String {
        val diff = vb - va
        val t = if (abs(diff) < 1e-4f) 0.5f else ((level - va) / diff).coerceIn(0f, 1f)
        val px = xa + t * (xb - xa)
        val py = ya + t * (yb - ya)
        val n = (1 shl z).toDouble()
        val lon = (tx + px / 256.0) / n * 360.0 - 180.0
        val latRad = atan(sinh(PI * (1.0 - 2.0 * (ty + py / 256.0) / n)))
        val lat = Math.toDegrees(latRad)
        return StringBuilder(24).apply {
            append('[')
            appendFixed5Decimals(this, lon)
            append(',')
            appendFixed5Decimals(this, lat)
            append(']')
        }.toString()
    }

    internal fun appendFixed5Decimals(sb: StringBuilder, value: Double) {
        val scaled = kotlin.math.round(value * 100_000.0).toLong()
        if (scaled < 0L) sb.append('-')
        val absScaled = abs(scaled)
        sb.append(absScaled / 100_000L)
        sb.append('.')
        val frac = absScaled % 100_000L
        if (frac < 10_000L) sb.append('0')
        if (frac < 1_000L) sb.append('0')
        if (frac < 100L) sb.append('0')
        if (frac < 10L) sb.append('0')
        sb.append(frac)
    }

    internal fun lonToTileXDouble(lon: Double, z: Int): Double {
        return (lon + 180.0) / 360.0 * (1 shl z)
    }

    internal fun latToTileYDouble(lat: Double, z: Int): Double {
        val latRad = Math.toRadians(lat.coerceIn(-85.0511, 85.0511))
        return (1.0 - asinh(tan(latRad)) / PI) / 2.0 * (1 shl z)
    }

    internal fun lonToTileX(lon: Double, z: Int): Int = lonToTileXDouble(lon, z).toInt()

    internal fun latToTileY(lat: Double, z: Int): Int = latToTileYDouble(lat, z).toInt()
}
