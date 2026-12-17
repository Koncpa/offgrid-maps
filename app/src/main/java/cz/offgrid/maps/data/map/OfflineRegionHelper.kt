package cz.offgrid.maps.data.map

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import cz.offgrid.maps.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.offline.*
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread
import kotlin.math.hypot
import kotlin.math.max

/**
 * Data model for a saved offline map region displayed in the overview list.
 */
data class SavedOfflineRegion(
    val id: Long,
    val rawMetadata: String,
    val displayName: String,
    val centerLat: Double,
    val centerLon: Double,
    val isDefaultJmk: Boolean
)

/**
 * Predefined region in the global catalog (`catalog.json` in `Koncpa/offgrid-maps-data`)
 * for one-tap offline download.
 */
data class OfflinePresetRegion(
    val id: String,
    val title: String,
    val subtitle: String,
    val centerLat: Double,
    val centerLon: Double,
    val latSpanDeg: Double = 0.50,
    val lonSpanDeg: Double = 0.75,
    val countryCode: String = "CZ",
    val countryName: String = "Czechia – Regions",
    val packagePath: String = "maps/cz/$id",
    val continent: String = OfflineRegionHelper.resolveContinent(countryCode),
    val releaseTag: String? = null,
    val assetName: String? = null,
    val releaseBaseUrl: String? = null
)

/**
 * Offline outdoor Point of Interest (spring/water source, shelter/hut, mountain saddle, landmark, or rescue point).
 */
data class OutdoorPoi(
    val category: String,
    val label: String,
    val lat: Double,
    val lon: Double
)

/**
 * Offline map region manager connected to CDN / GitHub Releases (`Koncpa/offgrid-maps-data`),
 * dynamically loading `catalog.json` worldwide and pre-built map packages.
 */
object OfflineRegionHelper {

    internal const val DEFAULT_FALLBACK_LAT = 46.0207 // Zermatt / Swiss Alps (neutral global fallback before first GPS fix)
    internal const val DEFAULT_FALLBACK_LON = 7.7491

    private const val REGION_NAME_JMK = "Jihomoravsky_kraj_z14_v3"
    private const val MAP_PREFS_NAME = "offgrid_map_prefs"
    private const val KEY_LAST_LAT = "last_viewport_lat"
    private const val KEY_LAST_LON = "last_viewport_lon"
    private const val KEY_OFFLINE_PROMPT_DISMISSED = "offline_prompt_dismissed"
    private const val KEY_UNIT_PREFERENCE = "unit_preference"
    private const val CACHED_CATALOG_FILE = "cached_github_catalog.json"
    private const val ASSET_DEFAULT_CATALOG_FILE = "default_catalog.json"
    private const val ASSET_JMK_POIS_FILE = "jmk_outdoor_pois.geojson"
    private const val PACKAGES_DIR = "github_regions"
    private const val TRAILS_FRAGMENT_FILE = "trails.features"
    private const val POIS_FRAGMENT_FILE = "pois.features"

    private val trailExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val releaseAssetUrlCache = ConcurrentHashMap<String, Map<String, String>>()
    private val downloadLock = Any()
    private val pendingDownloadQueue = mutableListOf<OfflinePresetRegion>()
    private var activeWifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var boundWifiNetwork: Network? = null
    private var activeWifiLock: WifiManager.WifiLock? = null
    private var activeDownloadWakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var activeCatalogReleaseBaseUrl: String? = null
    @Volatile
    private var activeDownloadId: String? = null

    private val _statusText = MutableStateFlow("NO MAP")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _activeDownloadTitle = MutableStateFlow<String?>(null)
    val activeDownloadTitle: StateFlow<String?> = _activeDownloadTitle.asStateFlow()

    private val _queuedRegions = MutableStateFlow<List<OfflinePresetRegion>>(emptyList())
    val queuedRegions: StateFlow<List<OfflinePresetRegion>> = _queuedRegions.asStateFlow()

    private val _downloadError = MutableStateFlow<String?>(null)
    val downloadError: StateFlow<String?> = _downloadError.asStateFlow()

    private val _isOfflineReady = MutableStateFlow(false)
    val isOfflineReady: StateFlow<Boolean> = _isOfflineReady.asStateFlow()

    private val _isSavedRegionsLoaded = MutableStateFlow(false)
    val isSavedRegionsLoaded: StateFlow<Boolean> = _isSavedRegionsLoaded.asStateFlow()

    private val _isGlobalCatalogLoaded = MutableStateFlow(false)
    val isGlobalCatalogLoaded: StateFlow<Boolean> = _isGlobalCatalogLoaded.asStateFlow()

    private val _savedRegions = MutableStateFlow<List<SavedOfflineRegion>>(emptyList())
    val savedRegions: StateFlow<List<SavedOfflineRegion>> = _savedRegions.asStateFlow()

    @Volatile
    private var lastSavedCenterLat = Double.NaN
    @Volatile
    private var lastSavedCenterLon = Double.NaN

    fun isOfflinePromptDismissed(context: Context): Boolean =
        context.getSharedPreferences(MAP_PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_OFFLINE_PROMPT_DISMISSED, false)

    fun setOfflinePromptDismissed(context: Context, dismissed: Boolean) {
        context.getSharedPreferences(MAP_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_OFFLINE_PROMPT_DISMISSED, dismissed)
            .apply()
    }

    fun loadUnitPreference(context: Context): cz.offgrid.maps.domain.model.UnitPreference {
        val raw = context.getSharedPreferences(MAP_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_UNIT_PREFERENCE, null)
        return cz.offgrid.maps.domain.model.UnitPreference.fromStorageKey(raw)
    }

    fun setUnitPreference(context: Context, preference: cz.offgrid.maps.domain.model.UnitPreference) {
        context.getSharedPreferences(MAP_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_UNIT_PREFERENCE, preference.storageKey)
            .apply()
    }

    internal fun isDeviceMeasurementImperial(): Boolean {
        return try {
            val uLocale = android.icu.util.ULocale.getDefault(android.icu.util.ULocale.Category.FORMAT)
            android.icu.util.LocaleData.getMeasurementSystem(uLocale) == android.icu.util.LocaleData.MeasurementSystem.US
        } catch (_: Throwable) {
            cz.offgrid.maps.domain.model.UnitFormatter.isImperialCountry(Locale.getDefault())
        }
    }

    fun resolveUnitSystem(
        context: Context,
        preference: cz.offgrid.maps.domain.model.UnitPreference = loadUnitPreference(context)
    ): cz.offgrid.maps.domain.model.UnitSystem =
        cz.offgrid.maps.domain.model.UnitFormatter.resolveSystem(preference, isDeviceMeasurementImperial())

    internal fun shouldPersistLastKnownCenter(
        lastLat: Double,
        lastLon: Double,
        newLat: Double,
        newLon: Double,
        force: Boolean = false
    ): Boolean {
        if (force || lastLat.isNaN() || lastLon.isNaN()) return true
        // ~0.0014 deg lat (~155 m) or ~0.0020 deg lon (~145 m at 49 deg N) avoids flushing XML every 1.5 s
        return kotlin.math.abs(newLat - lastLat) >= 0.0014 || kotlin.math.abs(newLon - lastLon) >= 0.0020
    }

    fun saveLastKnownCenter(context: Context, lat: Double, lon: Double, force: Boolean = false) {
        if (!shouldPersistLastKnownCenter(lastSavedCenterLat, lastSavedCenterLon, lat, lon, force)) {
            return
        }
        lastSavedCenterLat = lat
        lastSavedCenterLon = lon
        context.getSharedPreferences(MAP_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_LAST_LAT, lat.toFloat())
            .putFloat(KEY_LAST_LON, lon.toFloat())
            .apply()
    }

    fun loadLastKnownCenter(context: Context): Pair<Double, Double> {
        val prefs = context.getSharedPreferences(MAP_PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_LAST_LAT) && prefs.contains(KEY_LAST_LON)) {
            return prefs.getFloat(KEY_LAST_LAT, DEFAULT_FALLBACK_LAT.toFloat()).toDouble() to
                prefs.getFloat(KEY_LAST_LON, DEFAULT_FALLBACK_LON.toFloat()).toDouble()
        }
        val savedFirst = _savedRegions.value.firstOrNull()
        if (savedFirst != null) {
            return savedFirst.centerLat to savedFirst.centerLon
        }
        return DEFAULT_FALLBACK_LAT to DEFAULT_FALLBACK_LON
    }

    private val northAmericaCodes = setOf(
        "US", "CA", "MX", "GL", "BS", "BZ", "CR", "CU", "DO", "GP", "GT", "HN", "HT", "JM", "MQ", "NI", "PA", "SV"
    )
    private val southAmericaCodes = setOf(
        "AR", "BO", "BR", "CL", "CO", "EC", "FK", "GF", "GY", "PE", "PY", "SR", "UY", "VE"
    )
    private val asiaCodes = setOf(
        "AE", "AF", "AM", "AZ", "BD", "BH", "BN", "BT", "CN", "ID", "IL", "IN", "IQ", "IR",
        "JO", "JP", "KG", "KH", "KP", "KR", "KW", "KZ", "LA", "LB", "LK", "MM", "MN", "MV",
        "MY", "NP", "OM", "PH", "PK", "PS", "QA", "SA", "SG", "SY", "TH", "TJ", "TL", "TM",
        "TW", "UZ", "VN", "YE"
    )
    private val africaCodes = setOf(
        "AO", "BF", "BI", "BJ", "BW", "CD", "CF", "CG", "CI", "CM", "CV", "DJ", "DZ", "EG",
        "ER", "ET", "GA", "GH", "GM", "GN", "GQ", "GW", "KE", "KM", "LR", "LS", "LY", "MA",
        "MG", "ML", "MR", "MU", "MW", "MZ", "NA", "NE", "NG", "RE", "RW", "SC", "SD", "SL",
        "SN", "SO", "SS", "ST", "SZ", "TD", "TG", "TN", "TZ", "UG", "YT", "ZA", "ZM", "ZW"
    )
    private val oceaniaCodes = setOf(
        "AU", "NZ", "CK", "FJ", "FM", "KI", "MH", "NC", "NR", "NU", "PF", "PG", "PW", "SB", "TO", "TV", "VU", "WS"
    )

    fun resolveContinent(countryCode: String): String {
        val code = countryCode.uppercase(Locale.US)
        return when {
            code in northAmericaCodes -> "North America"
            code in southAmericaCodes -> "South America"
            code in asiaCodes -> "Asia"
            code in africaCodes -> "Africa"
            code in oceaniaCodes -> "Australia & Oceania"
            else -> "Europe"
        }
    }

    /**
     * Built-in default catalog of Czech regions (available even offline before first GitHub sync).
     */
    val presetRegions: List<OfflinePresetRegion> = listOf(
        OfflinePresetRegion("jihomoravsky_kraj", "South Moravia", "Brno, Pálava, Moravian Karst, Podyjí, Znojmo", 49.08, 16.58, 0.78, 1.30),
        OfflinePresetRegion("kraj_vysocina", "Vysočina Region", "Jihlava, Třebíč, Žďár n. S., Havl. Brod", 49.45, 15.68, 0.55, 0.75),
        OfflinePresetRegion("jihocesky_kraj", "South Bohemia", "Č. Budějovice, Tábor, Č. Krumlov, Písek", 49.05, 14.48, 0.65, 0.90),
        OfflinePresetRegion("zlinsky_kraj", "Zlín Region", "Zlín, Vsetín, Uh. Hradiště, Kroměříž", 49.22, 17.72, 0.50, 0.70),
        OfflinePresetRegion("olomoucky_kraj", "Olomouc Region", "Olomouc, Přerov, Prostějov, Šumperk", 49.72, 17.18, 0.65, 0.75),
        OfflinePresetRegion("moravskoslezsky_kraj", "Moravian-Silesian", "Ostrava, Opava, Frýdek-Místek, Bruntál", 49.78, 18.12, 0.60, 0.85),
        OfflinePresetRegion("pardubicky_kraj", "Pardubice Region", "Pardubice, Chrudim, Svitavy, Ústí n. O.", 49.92, 16.15, 0.50, 0.80),
        OfflinePresetRegion("kralovehradecky_kraj", "Hradec Králové Region", "Hradec Králové, Trutnov, Náchod, Jičín", 50.38, 15.82, 0.55, 0.75),
        OfflinePresetRegion("stredocesky_kraj", "Central Bohemia", "Beroun, Kladno, M. Boleslav, Příbram", 49.98, 14.55, 0.65, 0.95),
        OfflinePresetRegion("praha", "Prague & Surroundings", "Prague, Karlštejn, Bohemian Karst", 50.08, 14.43, 0.30, 0.42),
        OfflinePresetRegion("plzensky_kraj", "Plzeň Region", "Plzeň, Klatovy, Domažlice, Tachov", 49.58, 13.28, 0.65, 0.80),
        OfflinePresetRegion("liberecky_kraj", "Liberec Region", "Liberec, Jablonec n. N., Česká Lípa, Semily", 50.72, 15.05, 0.45, 0.65),
        OfflinePresetRegion("ustecky_kraj", "Ústí nad Labem Region", "Ústí n. L., Děčín, Most, Teplice, Chomutov", 50.55, 13.85, 0.55, 0.85),
        OfflinePresetRegion("karlovarsky_kraj", "Karlovy Vary Region", "Karlovy Vary, Cheb, Sokolov, Mar. Lázně", 50.18, 12.75, 0.45, 0.65)
    )

    private val _catalogRegions = MutableStateFlow<List<OfflinePresetRegion>>(presetRegions)
    val catalogRegions: StateFlow<List<OfflinePresetRegion>> = _catalogRegions.asStateFlow()

    private val _customTrailsGeoJson = MutableStateFlow<String?>(null)
    val customTrailsGeoJson: StateFlow<String?> = _customTrailsGeoJson.asStateFlow()

    @Volatile
    private var activePoiKey: String? = null

    private val _customPoisGeoJson = MutableStateFlow<String?>(null)
    val customPoisGeoJson: StateFlow<String?> = _customPoisGeoJson.asStateFlow()

    private val _activePois = MutableStateFlow<List<OutdoorPoi>>(emptyList())
    val activePois: StateFlow<List<OutdoorPoi>> = _activePois.asStateFlow()

    @Volatile
    private var isInitialized = false
    @Volatile
    private var isDownloading = false
    @Volatile
    private var isVectorDownloadInFlight = false
    @Volatile
    private var isPackageSyncInFlight = false
    @Volatile
    private var isUserBrowsingMap = false
    @Volatile
    private var lastViewportLat = DEFAULT_FALLBACK_LAT
    @Volatile
    private var lastViewportLon = DEFAULT_FALLBACK_LON

    @Volatile
    private var localStyleServerPort: Int = 0
    @Volatile
    private var localStyleServerToken: String = ""

    private val OFFLINE_DOWNLOAD_STYLE_JSON = """
        {
          "version": 8,
          "name": "OffGrid Download Definition",
          "glyphs": "https://tiles.openfreemap.org/fonts/{fontstack}/{range}.pbf",
          "sources": {
            "offline_source": {
              "type": "vector",
              "tiles": ["https://tiles.openfreemap.org/planet/20261025_080012_pt/{z}/{x}/{y}.pbf"],
              "minzoom": 0,
              "maxzoom": 14
            }
          },
          "layers": [
            {
              "id": "place_labels",
              "type": "symbol",
              "source": "offline_source",
              "source-layer": "place",
              "layout": {
                "text-field": ["get", "name"],
                "text-font": ["Noto Sans Regular"],
                "text-size": 11
              }
            }
          ]
        }
    """.trimIndent()

    private const val MAX_LOCAL_HEADER_LINES = 64
    private const val MAX_LOCAL_HEADER_LINE_BYTES = 4096

    internal fun isValidLocalStyleRequestLine(requestLine: String?, expectedPath: String): Boolean {
        val parts = requestLine?.trim()?.split(' ') ?: return false
        if (parts.size < 2) return false
        val method = parts[0]
        if (method != "GET" && method != "HEAD") return false
        return java.security.MessageDigest.isEqual(
            parts[1].toByteArray(StandardCharsets.US_ASCII),
            expectedPath.toByteArray(StandardCharsets.US_ASCII)
        )
    }

    internal fun readBoundedHeaderLine(input: InputStream, maxBytes: Int = MAX_LOCAL_HEADER_LINE_BYTES): String? {
        val buf = ByteArrayOutputStream(128)
        var count = 0
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (count == 0) null else buf.toString(StandardCharsets.US_ASCII.name())
            }
            if (b == '\n'.code) {
                break
            }
            if (b != '\r'.code) {
                if (++count > maxBytes) {
                    throw IllegalArgumentException("Local HTTP header line exceeded $maxBytes bytes")
                }
                buf.write(b)
            }
        }
        return buf.toString(StandardCharsets.US_ASCII.name())
    }

    @Synchronized
    internal fun ensureLocalStyleServerUrl(): String {
        if (localStyleServerPort > 0 && localStyleServerToken.isNotEmpty()) {
            return "http://127.0.0.1:$localStyleServerPort/$localStyleServerToken/style.json"
        }
        val tokenBytes = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val token = tokenBytes.joinToString("") { "%02x".format(Locale.US, it) }
        val expectedPath = "/$token/style.json"
        val serverSocket = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        localStyleServerPort = serverSocket.localPort
        localStyleServerToken = token
        val bodyBytes = OFFLINE_DOWNLOAD_STYLE_JSON.toByteArray(StandardCharsets.UTF_8)
        val notFoundBytes = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            .toByteArray(StandardCharsets.US_ASCII)

        thread(name = "OffGridLocalStyleServer", isDaemon = true) {
            while (!serverSocket.isClosed) {
                try {
                    serverSocket.accept().use { client ->
                        client.soTimeout = 1500
                        val input = client.getInputStream()
                        val requestLine = readBoundedHeaderLine(input)
                        var linesRead = 1
                        while (true) {
                            val line = readBoundedHeaderLine(input)
                            if (line == null || line.isEmpty()) break
                            if (++linesRead > MAX_LOCAL_HEADER_LINES) {
                                throw IllegalArgumentException("Too many local HTTP header lines")
                            }
                        }
                        val out = client.getOutputStream()
                        if (!isValidLocalStyleRequestLine(requestLine, expectedPath)) {
                            out.write(notFoundBytes)
                            out.flush()
                            return@use
                        }
                        val isHead = requestLine?.trimStart()?.startsWith("HEAD ") == true
                        val header = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Type: application/json; charset=utf-8\r\n")
                            append("Content-Length: ${bodyBytes.size}\r\n")
                            append("Connection: close\r\n\r\n")
                        }.toByteArray(StandardCharsets.UTF_8)

                        out.write(header)
                        if (!isHead) {
                            out.write(bodyBytes)
                        }
                        out.flush()
                    }
                } catch (_: Exception) {
                }
            }
        }
        return "http://127.0.0.1:$localStyleServerPort$expectedPath"
    }

    fun setBrowsingMode(browsing: Boolean) {
        isUserBrowsingMap = browsing
        if (browsing) {
            MapLibre.setConnected(true)
        } else if (!isDownloading && _isOfflineReady.value) {
            MapLibre.setConnected(false)
        }
    }

    /**
     * Refreshes the list of all saved offline regions in watch storage and automatically
     * removes older duplicate entries.
     */
    fun refreshSavedRegions(context: Context) {
        val offlineManager = OfflineManager.getInstance(context)
        offlineManager.listOfflineRegions(object : OfflineManager.ListOfflineRegionsCallback {
            override fun onList(offlineRegions: Array<OfflineRegion>?) {
                val sortedRegions = offlineRegions?.sortedByDescending { it.id } ?: emptyList()
                val uniqueMapped = mutableListOf<SavedOfflineRegion>()
                val seenTitles = mutableSetOf<String>()

                for (region in sortedRegions) {
                    val rawMeta = String(region.metadata, StandardCharsets.UTF_8)
                    val bounds = region.definition.bounds
                    val centerLat = bounds?.center?.latitude ?: DEFAULT_FALLBACK_LAT
                    val centerLon = bounds?.center?.longitude ?: DEFAULT_FALLBACK_LON
                    val isJmk = rawMeta.startsWith("Jihomoravsky_kraj")
                    val title = if (isJmk) {
                        "South Moravia"
                    } else if (rawMeta.contains("|")) {
                        val rawTitle = rawMeta.substringAfter("|")
                        if (rawTitle == "Jihomoravský kraj") "South Moravia" else rawTitle
                    } else {
                        resolveCzechRegionTitle(centerLat, centerLon)
                    }

                    // Delete older duplicate versions of the same region from the database
                    if (!seenTitles.add(title)) {
                        region.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
                            override fun onDelete() {}
                            override fun onError(error: String) {}
                        })
                        continue
                    }

                    uniqueMapped.add(
                        SavedOfflineRegion(
                            id = region.id,
                            rawMetadata = rawMeta,
                            displayName = title,
                            centerLat = centerLat,
                            centerLon = centerLon,
                            isDefaultJmk = isJmk
                        )
                    )
                }

                // Keep default South Moravia at the top, followed by newest regions
                val sorted = uniqueMapped.sortedWith(
                    compareByDescending<SavedOfflineRegion> { it.isDefaultJmk }
                        .thenByDescending { it.id }
                )
                _savedRegions.value = sorted
                val hasRegions = sorted.isNotEmpty()
                _isOfflineReady.value = hasRegions
                _isSavedRegionsLoaded.value = true
                if (!isDownloading) {
                    _statusText.value = if (hasRegions) "OFFLINE" else "NO MAP"
                    if (!hasRegions) {
                        MapLibre.setConnected(true)
                    }
                }
            }

            override fun onError(error: String) {
            }
        })
    }

    /**
     * Deletes the selected offline region from the watch database.
     */
    fun deleteOfflineRegion(context: Context, regionId: Long) {
        _savedRegions.value.firstOrNull { it.id == regionId }?.let { region ->
            deleteTrailPackage(context, region.displayName, region.rawMetadata)
        }
        val offlineManager = OfflineManager.getInstance(context)
        offlineManager.listOfflineRegions(object : OfflineManager.ListOfflineRegionsCallback {
            override fun onList(offlineRegions: Array<OfflineRegion>?) {
                val target = offlineRegions?.firstOrNull { it.id == regionId } ?: return
                target.delete(object : OfflineRegion.OfflineRegionDeleteCallback {
                    override fun onDelete() {
                        refreshSavedRegions(context)
                    }

                    override fun onError(error: String) {
                        refreshSavedRegions(context)
                    }
                })
            }

            override fun onError(error: String) {
            }
        })
    }

    /**
     * Initializes offline region state around the user's current/last known coordinates without
     * forcing a hardcoded South Moravia vector download for users in other regions.
     */
    fun initializeOfflineRegions(context: Context, centerLat: Double, centerLon: Double) {
        ContourTileManager.loadCachedCustomContours(context, centerLat, centerLon)
        updateTrailsForViewport(context, centerLat, centerLon)
        if (isInitialized) {
            refreshSavedRegions(context)
            return
        }
        isInitialized = true

        val offlineManager = OfflineManager.getInstance(context)
        offlineManager.setOfflineMapboxTileCountLimit(80000L)

        offlineManager.listOfflineRegions(object : OfflineManager.ListOfflineRegionsCallback {
            override fun onList(offlineRegions: Array<OfflineRegion>?) {
                refreshSavedRegions(context)
                val regions = offlineRegions ?: emptyArray()
                if (regions.isEmpty()) {
                    _isOfflineReady.value = false
                    _statusText.value = "NO MAP"
                    _isSavedRegionsLoaded.value = true
                    MapLibre.setConnected(true)
                    return
                }

                // Resume the latest region if its download was interrupted, otherwise lock offline mode
                val latest = regions.maxByOrNull { it.id } ?: return
                latest.getStatus(object : OfflineRegion.OfflineRegionStatusCallback {
                    override fun onStatus(status: OfflineRegionStatus?) {
                        if (status != null && !status.isComplete) {
                            startRegionDownload(context, latest)
                        } else {
                            finishDownloadPart(context, vectorDone = true)
                        }
                    }

                    override fun onError(error: String?) {
                        finishDownloadPart(context, vectorDone = true)
                    }
                })
            }

            override fun onError(error: String) {
                _statusText.value = "NO MAP"
                _isSavedRegionsLoaded.value = true
            }
        })
    }

    private fun startRegionDownload(context: Context, offlineRegion: OfflineRegion) {
        synchronized(downloadLock) {
            isDownloading = true
            isVectorDownloadInFlight = true
        }
        acquireDownloadWifiAndWakeLocks(context)
        _downloadError.value = null
        MapLibre.setConnected(true)
        offlineRegion.setDownloadState(OfflineRegion.STATE_ACTIVE)
        offlineRegion.setObserver(object : OfflineRegion.OfflineRegionObserver {
            override fun onStatusChanged(status: OfflineRegionStatus) {
                if (status.isComplete) {
                    offlineRegion.setDownloadState(OfflineRegion.STATE_INACTIVE)
                    _downloadError.value = null
                    finishDownloadPart(context, vectorDone = true)
                } else if (status.requiredResourceCount > 0) {
                    val pct = (100.0 * status.completedResourceCount / status.requiredResourceCount)
                        .toInt()
                        .coerceIn(0, 99)
                    _statusText.value = "DL $pct%"
                }
            }

            override fun onError(error: OfflineRegionError) {
                offlineRegion.setDownloadState(OfflineRegion.STATE_INACTIVE)
                _downloadError.value = "Connection lost – check Wi-Fi"
                finishDownloadPart(context, vectorDone = true)
            }

            override fun mapboxTileCountLimitExceeded(limit: Long) {
                offlineRegion.setDownloadState(OfflineRegion.STATE_INACTIVE)
                _downloadError.value = "Storage limit reached – delete old region"
                finishDownloadPart(context, vectorDone = true)
            }
        })
    }

    /**
     * Loads the offline region catalog from local cache, falling back to the bundled
     * `default_catalog.json` asset if the cache is missing, corrupt, or empty.
     */
    internal fun loadLocalCatalog(context: Context): Boolean {
        val cacheFile = File(context.filesDir, CACHED_CATALOG_FILE)
        if (cacheFile.exists() && cacheFile.length() > 10L) {
            val cachedList = try {
                parseCatalogJson(cacheFile.readText())
            } catch (_: Exception) {
                null
            }
            if (!cachedList.isNullOrEmpty()) {
                _catalogRegions.value = cachedList
                _isGlobalCatalogLoaded.value = true
                return true
            }
        }
        return try {
            val assetJson = context.assets.open(ASSET_DEFAULT_CATALOG_FILE).bufferedReader().use { it.readText() }
            val bundledList = parseCatalogJson(assetJson)
            if (!bundledList.isNullOrEmpty()) {
                _catalogRegions.value = bundledList
                _isGlobalCatalogLoaded.value = true
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    internal const val CATALOG_SYNC_COOLDOWN_MS = 15L * 60L * 1000L
    internal const val CATALOG_SYNC_RETRY_COOLDOWN_MS = 60L * 1000L
    private val catalogSyncLock = Any()
    private var catalogSyncInFlight = false
    private var lastCatalogSyncElapsedMs = 0L
    private var lastCatalogSyncSucceeded = false

    internal fun shouldStartRemoteCatalogSync(
        lastAttemptElapsedMs: Long,
        lastAttemptSucceeded: Boolean,
        nowElapsedMs: Long,
        force: Boolean = false
    ): Boolean {
        if (force || lastAttemptElapsedMs == 0L) return true
        val cooldown = if (lastAttemptSucceeded) CATALOG_SYNC_COOLDOWN_MS else CATALOG_SYNC_RETRY_COOLDOWN_MS
        return (nowElapsedMs - lastAttemptElapsedMs) >= cooldown
    }

    /**
     * Loads the local cached/bundled catalog off the UI thread (only when not yet loaded in memory)
     * and refreshes `catalog.json` from CDN / GitHub at most once per cooldown interval so repeated
     * menu opens never stall the main thread or wake the watch radio unnecessarily.
     */
    fun syncCatalogFromGithub(context: Context, force: Boolean = false) {
        val appCtx = context.applicationContext
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val needsLocalLoad = !_isGlobalCatalogLoaded.value
        val shouldFetchRemote: Boolean
        synchronized(catalogSyncLock) {
            if (catalogSyncInFlight) return
            shouldFetchRemote = shouldStartRemoteCatalogSync(
                lastAttemptElapsedMs = lastCatalogSyncElapsedMs,
                lastAttemptSucceeded = lastCatalogSyncSucceeded,
                nowElapsedMs = nowElapsed,
                force = force
            )
            if (!needsLocalLoad && !shouldFetchRemote) return
            catalogSyncInFlight = true
            if (shouldFetchRemote) {
                lastCatalogSyncElapsedMs = nowElapsed.coerceAtLeast(1L)
                lastCatalogSyncSucceeded = false
            }
        }

        thread(name = "OffGridCatalogSync", isDaemon = true) {
            var remoteUpdated = false
            try {
                if (!_isGlobalCatalogLoaded.value) {
                    loadLocalCatalog(appCtx)
                }
                if (!shouldFetchRemote) return@thread

                val cacheFile = File(appCtx.filesDir, CACHED_CATALOG_FILE)
                val repo = BuildConfig.MAPS_GITHUB_REPO.ifBlank { "Koncpa/offgrid-maps-data" }
                val cdnBase = (activeCatalogReleaseBaseUrl ?: BuildConfig.MAPS_CDN_BASE_URL)
                    .trim()
                    .trimEnd('/')
                val candidates = buildList {
                    if (cdnBase.isNotBlank() && isAllowedCatalogBaseUrl(cdnBase)) {
                        add("$cdnBase/catalog.json" to false)
                    }
                    add("https://raw.githubusercontent.com/$repo/main/catalog.json" to true)
                }
                val token = BuildConfig.MAPS_GITHUB_TOKEN
                for ((catalogUrl, sendToken) in candidates) {
                    val headers = if (sendToken && token.isNotBlank()) {
                        mapOf("Authorization" to "Bearer $token")
                    } else {
                        emptyMap()
                    }
                    val conn = openConnectionWithSafeRedirects(
                        initialUrl = catalogUrl,
                        connectTimeoutMs = 5000,
                        readTimeoutMs = 5000,
                        headers = headers
                    ) ?: continue
                    try {
                        if (conn.responseCode in 200..299) {
                            val jsonText = conn.inputStream.use { readBoundedUtf8Text(it, MAX_CATALOG_JSON_BYTES) }
                            val parsed = if (jsonText != null) parseCatalogJson(jsonText) else null
                            if (jsonText != null && !parsed.isNullOrEmpty()) {
                                val tmpFile = File(appCtx.filesDir, ".$CACHED_CATALOG_FILE.tmp")
                                tmpFile.writeText(jsonText)
                                if (!tmpFile.renameTo(cacheFile)) {
                                    cacheFile.writeText(jsonText)
                                    tmpFile.delete()
                                }
                                _catalogRegions.value = parsed
                                _isGlobalCatalogLoaded.value = true
                                remoteUpdated = true
                            }
                        }
                    } finally {
                        conn.disconnect()
                    }
                    if (remoteUpdated) break
                }
            } catch (_: Exception) {
            } finally {
                synchronized(catalogSyncLock) {
                    if (shouldFetchRemote) {
                        lastCatalogSyncElapsedMs = android.os.SystemClock.elapsedRealtime().coerceAtLeast(1L)
                        lastCatalogSyncSucceeded = remoteUpdated
                    }
                    catalogSyncInFlight = false
                }
            }
        }
    }

    internal data class ZipExtractResult(
        val trailsOk: Boolean,
        val poisOk: Boolean,
        val contoursOk: Boolean
    )

    private class NonClosingInputStream(input: InputStream) : FilterInputStream(input) {
        override fun close() {}
    }

    /** Hard cap (5 MB) on remote catalog/release JSON payloads to prevent OOM from rogue endpoints. */
    internal const val MAX_CATALOG_JSON_BYTES = 5L * 1024L * 1024L

    /** Hard cap (64 KB) on region_meta.json entries inside ZIP/raw packages. */
    internal const val MAX_REGION_META_BYTES = 64L * 1024L

    /** Hard cap (64 MB) on decompressed feature arrays to defend against GZIP decompression bombs. */
    internal const val MAX_DECOMPRESSED_FEATURE_BYTES = 64L * 1024L * 1024L

    internal fun readBoundedUtf8Text(input: InputStream, maxBytes: Long): String? {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) return null
            if (n > 0) baos.write(buf, 0, n)
        }
        return baos.toString(StandardCharsets.UTF_8.name())
    }

    internal fun writeBoundedStreamToFile(
        input: InputStream,
        targetFile: File,
        maxBytes: Long = MAX_REGION_META_BYTES
    ): Boolean {
        val buf = ByteArray(8 * 1024)
        var total = 0L
        var exceeded = false
        targetFile.outputStream().use { out ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    exceeded = true
                    break
                }
                if (n > 0) out.write(buf, 0, n)
            }
        }
        if (exceeded) {
            targetFile.delete()
            return false
        }
        return true
    }

    /**
     * Streams a `.geojson.gz` FeatureCollection directly to [targetFile] extracting only the inner
     * elements of `"features":[...]`, using ~48 KB of memory instead of buffering whole Strings on the heap.
     */
    internal fun streamFeatureArrayFromGzip(
        gzippedStream: InputStream,
        targetFile: File,
        maxDecompressedBytes: Long = MAX_DECOMPRESSED_FEATURE_BYTES
    ): Boolean {
        return try {
            var totalDecompressed = 0L
            GZIPInputStream(NonClosingInputStream(gzippedStream), 16 * 1024).use { gzis ->
                val marker = "\"features\":[".toByteArray(StandardCharsets.US_ASCII)
                val header = ByteArrayOutputStream(512)
                var markerPos = -1
                val probe = ByteArray(1024)
                while (header.size() < 8192) {
                    val n = gzis.read(probe)
                    if (n < 0) break
                    totalDecompressed += n
                    if (totalDecompressed > maxDecompressedBytes) {
                        targetFile.delete()
                        return false
                    }
                    header.write(probe, 0, n)
                    val cur = header.toByteArray()
                    val idx = indexOfBytes(cur, marker)
                    if (idx >= 0) {
                        markerPos = idx
                        break
                    }
                }
                if (markerPos < 0) {
                    targetFile.writeText("")
                    return false
                }

                val headerBytes = header.toByteArray()
                val afterMarker = markerPos + marker.size
                val tailCap = 64
                val tail = ByteArray(tailCap)
                var tailLen = 0
                var startedWriting = false

                targetFile.outputStream().buffered(32 * 1024).use { out ->
                    fun pushChunk(chunk: ByteArray, offset: Int, length: Int) {
                        var i = offset
                        val end = offset + length
                        while (i < end) {
                            if (tailLen < tailCap) {
                                val take = minOf(tailCap - tailLen, end - i)
                                System.arraycopy(chunk, i, tail, tailLen, take)
                                tailLen += take
                                i += take
                            } else {
                                val space = end - i
                                if (space >= tailCap) {
                                    // Flush whole tail then write excess directly
                                    if (!startedWriting) {
                                        var s = 0
                                        while (s < tailLen && isAsciiWhitespace(tail[s])) s++
                                        if (s < tailLen) {
                                            out.write(tail, s, tailLen - s)
                                            startedWriting = true
                                        }
                                    } else {
                                        out.write(tail, 0, tailLen)
                                    }
                                    val excess = space - tailCap
                                    if (excess > 0) {
                                        var pos = i
                                        val excessEnd = i + excess
                                        if (!startedWriting) {
                                            while (pos < excessEnd && isAsciiWhitespace(chunk[pos])) pos++
                                        }
                                        if (pos < excessEnd) {
                                            out.write(chunk, pos, excessEnd - pos)
                                            startedWriting = true
                                        }
                                        i += excess
                                    }
                                    System.arraycopy(chunk, i, tail, 0, tailCap)
                                    tailLen = tailCap
                                    i += tailCap
                                } else {
                                    // Flush oldest `space` bytes from tail and shift
                                    if (!startedWriting) {
                                        var s = 0
                                        while (s < space && isAsciiWhitespace(tail[s])) s++
                                        if (s < space) {
                                            out.write(tail, s, space - s)
                                            startedWriting = true
                                        }
                                    } else {
                                        out.write(tail, 0, space)
                                    }
                                    System.arraycopy(tail, space, tail, 0, tailCap - space)
                                    System.arraycopy(chunk, i, tail, tailCap - space, space)
                                    i += space
                                }
                            }
                        }
                    }

                    if (afterMarker < headerBytes.size) {
                        pushChunk(headerBytes, afterMarker, headerBytes.size - afterMarker)
                    }
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = gzis.read(buf)
                        if (n < 0) break
                        totalDecompressed += n
                        if (totalDecompressed > maxDecompressedBytes) {
                            throw IllegalStateException("Decompressed GeoJSON exceeded $maxDecompressedBytes bytes")
                        }
                        if (n > 0) pushChunk(buf, 0, n)
                    }

                    // Trim trailing `]}` from tail
                    var endIdx = tailLen - 1
                    while (endIdx >= 0 && tail[endIdx] != ']'.code.toByte()) {
                        endIdx--
                    }
                    if (endIdx < 0) {
                        // File might exceed 64B? At minimum strip whitespace if malformed
                        endIdx = tailLen
                    }
                    var startIdx = 0
                    if (!startedWriting) {
                        while (startIdx < endIdx && isAsciiWhitespace(tail[startIdx])) startIdx++
                    }
                    while (endIdx > startIdx && isAsciiWhitespace(tail[endIdx - 1])) endIdx--
                    if (endIdx > startIdx) {
                        out.write(tail, startIdx, endIdx - startIdx)
                    }
                }
            }
            true
        } catch (_: Exception) {
            targetFile.delete()
            false
        }
    }

    private fun isAsciiWhitespace(b: Byte): Boolean =
        b == ' '.code.toByte() || b == '\n'.code.toByte() || b == '\r'.code.toByte() || b == '\t'.code.toByte()

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    internal const val MAX_PACKAGE_ZIP_BYTES = 128L * 1024L * 1024L
    internal const val MAX_PACKAGE_ZIP_ENTRIES = 16
    private const val MAX_HTTP_REDIRECTS = 3

    private class CountingBoundedInputStream(
        input: InputStream,
        private val maxBytes: Long
    ) : FilterInputStream(input) {
        private var bytesRead = 0L

        override fun read(): Int {
            val b = super.read()
            if (b >= 0 && ++bytesRead > maxBytes) {
                throw IllegalStateException("ZIP stream exceeded $maxBytes bytes")
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                bytesRead += n
                if (bytesRead > maxBytes) {
                    throw IllegalStateException("ZIP stream exceeded $maxBytes bytes")
                }
            }
            return n
        }
    }

    internal fun extractPackageZip(
        zipStream: InputStream,
        pkgDir: File,
        maxCompressedBytes: Long = MAX_PACKAGE_ZIP_BYTES,
        maxEntries: Int = MAX_PACKAGE_ZIP_ENTRIES,
        importContours: (InputStream) -> Boolean
    ): ZipExtractResult {
        var trailsOk = false
        var poisOk = false
        var contoursOk = false
        var entryCount = 0
        val seenEntries = HashSet<String>(8)
        return try {
            ZipInputStream(CountingBoundedInputStream(zipStream, maxCompressedBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (++entryCount > maxEntries) {
                        throw IllegalStateException("ZIP archive exceeded $maxEntries entries")
                    }
                    if (!entry.isDirectory && seenEntries.add(entry.name)) {
                        when (entry.name) {
                            "region_meta.json" -> {
                                writeBoundedStreamToFile(
                                    NonClosingInputStream(zis),
                                    File(pkgDir, "region_meta.json"),
                                    MAX_REGION_META_BYTES
                                )
                            }
                            "kct_trails.geojson.gz" -> {
                                trailsOk = streamFeatureArrayFromGzip(zis, File(pkgDir, TRAILS_FRAGMENT_FILE))
                            }
                            "outdoor_pois.geojson.gz" -> {
                                poisOk = streamFeatureArrayFromGzip(zis, File(pkgDir, POIS_FRAGMENT_FILE))
                            }
                            "contours_z12.tiles.gz" -> {
                                contoursOk = NonClosingInputStream(zis).use { importContours(it) }
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            ZipExtractResult(trailsOk, poisOk, contoursOk)
        } catch (_: IllegalStateException) {
            ZipExtractResult(trailsOk = false, poisOk = false, contoursOk = false)
        }
    }

    private val PRESET_ID_REGEX = Regex("^[a-z0-9_-]{1,64}$")
    private val SAFE_URL_SEGMENT_REGEX = Regex("^[A-Za-z0-9._-]{1,128}$")
    private val SAFE_PACKAGE_PATH_REGEX = Regex("^[A-Za-z0-9/_-]{1,128}$")

    internal fun isValidPresetId(id: String): Boolean = PRESET_ID_REGEX.matches(id)

    internal fun isValidPackagePath(path: String): Boolean {
        if (!SAFE_PACKAGE_PATH_REGEX.matches(path)) return false
        if (path.startsWith("/") || path.endsWith("/")) return false
        if (path.contains("..") || path.contains("//")) return false
        return true
    }

    internal fun isSafeHttpsRedirectUrl(rawUrl: String?): Boolean {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        return try {
            val parsed = URL(trimmed)
            if (!parsed.protocol.equals("https", ignoreCase = true)) return false
            if (!parsed.userInfo.isNullOrEmpty()) return false
            val host = parsed.host.lowercase(Locale.US)
            if (host.isBlank()) return false
            if (host == "localhost" || host.endsWith(".local") || host.startsWith("[")) return false
            if (host.startsWith("127.") || host.startsWith("10.") ||
                host.startsWith("192.168.") || host.startsWith("169.254.") ||
                host == "0.0.0.0"
            ) {
                return false
            }
            if (host.startsWith("172.")) {
                val secondOctet = host.substringAfter("172.").substringBefore(".").toIntOrNull()
                if (secondOctet != null && secondOctet in 16..31) return false
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun effectivePort(url: URL): Int = if (url.port != -1) url.port else url.defaultPort

    /**
     * Opens an [HttpURLConnection] while manually enforcing HTTPS-only, non-private redirects
     * (up to [maxRedirects] hops) and stripping `Authorization` headers on cross-origin redirects.
     */
    internal fun openConnectionWithSafeRedirects(
        initialUrl: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        headers: Map<String, String> = emptyMap(),
        maxRedirects: Int = MAX_HTTP_REDIRECTS
    ): HttpURLConnection? {
        var currentUrl = try {
            URL(initialUrl)
        } catch (_: Exception) {
            return null
        }
        val originProtocol = currentUrl.protocol.lowercase(Locale.US)
        val originHost = currentUrl.host.lowercase(Locale.US)
        val originPort = effectivePort(currentUrl)

        for (hop in 0..maxRedirects) {
            var conn: HttpURLConnection? = null
            try {
                val isSameOrigin = currentUrl.protocol.lowercase(Locale.US) == originProtocol &&
                    currentUrl.host.lowercase(Locale.US) == originHost &&
                    effectivePort(currentUrl) == originPort
                conn = (currentUrl.openConnection() as HttpURLConnection).apply {
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    instanceFollowRedirects = false
                    for ((k, v) in headers) {
                        if (k.equals("Authorization", ignoreCase = true) && !isSameOrigin) continue
                        setRequestProperty(k, v)
                    }
                }
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")?.trim()
                    conn.disconnect()
                    conn = null
                    if (hop == maxRedirects || location.isNullOrEmpty()) return null
                    val resolved = URL(currentUrl, location).toString()
                    if (!isSafeHttpsRedirectUrl(resolved)) return null
                    currentUrl = URL(resolved)
                } else {
                    return conn
                }
            } catch (_: Exception) {
                conn?.disconnect()
                return null
            }
        }
        return null
    }

    internal fun extractPresetIdFromMetadata(rawMetadata: String): String? {
        if (!rawMetadata.startsWith("Preset_")) return null
        val candidate = rawMetadata.removePrefix("Preset_").substringBefore("|")
        return candidate.takeIf { isValidPresetId(it) }
    }

    internal fun resolveSafePackageDir(baseDir: File, presetId: String): File? {
        if (!isValidPresetId(presetId)) return null
        return try {
            val baseCanonical = baseDir.canonicalPath
            val target = File(baseDir, presetId)
            val targetCanonical = target.canonicalPath
            val prefix = if (baseCanonical.endsWith(File.separator)) baseCanonical else baseCanonical + File.separator
            if (targetCanonical.startsWith(prefix)) target else null
        } catch (_: Exception) {
            null
        }
    }

    internal fun isAllowedCatalogBaseUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        return try {
            val parsed = URL(trimmed)
            if (!parsed.protocol.equals("https", ignoreCase = true)) return false
            if (!parsed.userInfo.isNullOrEmpty()) return false
            val host = parsed.host.lowercase(Locale.US)
            if (host.isBlank()) return false
            host == "github.com" ||
                host == "raw.githubusercontent.com" ||
                host == "objects.githubusercontent.com" ||
                host == "appmanufacture.dev" ||
                (host.endsWith(".workers.dev") && host.length > ".workers.dev".length) ||
                (host.endsWith(".r2.dev") && host.length > ".r2.dev".length) ||
                (host.endsWith(".appmanufacture.dev") && host.length > ".appmanufacture.dev".length)
        } catch (_: Exception) {
            false
        }
    }

    internal fun resolveCdnZipUrl(preset: OfflinePresetRegion, defaultCdnBaseUrl: String): String? {
        val base = (preset.releaseBaseUrl ?: defaultCdnBaseUrl).trim().trimEnd('/')
        val tag = preset.releaseTag?.takeIf { it.isNotBlank() } ?: return null
        if (!isAllowedCatalogBaseUrl(base)) return null
        if (!SAFE_URL_SEGMENT_REGEX.matches(tag) || tag.contains("..")) return null
        val asset = preset.assetName?.takeIf { it.isNotBlank() } ?: "${preset.id}.zip"
        if (!SAFE_URL_SEGMENT_REGEX.matches(asset) || asset.contains("..")) return null
        return "$base/releases/$tag/$asset"
    }

    internal fun parseCatalogJson(jsonText: String): List<OfflinePresetRegion>? {
        return try {
            val root = JSONObject(jsonText)
            val rootReleaseBase = root.optString("releaseBaseUrl", "")
                .trim()
                .trimEnd('/')
                .takeIf { it.isNotBlank() && isAllowedCatalogBaseUrl(it) }
            if (rootReleaseBase != null) {
                activeCatalogReleaseBaseUrl = rootReleaseBase
            }
            val countries = root.optJSONArray("countries") ?: return null
            val result = mutableListOf<OfflinePresetRegion>()
            for (i in 0 until countries.length()) {
                val countryObj = countries.getJSONObject(i)
                val countryCode = countryObj.optString("countryCode", "CZ")
                val countryName = countryObj.optString("countryName", "Czechia – Regions")
                val continent = countryObj.optString("continent", "").takeIf { it.isNotBlank() }
                    ?: resolveContinent(countryCode)
                val regions = countryObj.optJSONArray("regions") ?: continue
                for (j in 0 until regions.length()) {
                    val reg = regions.getJSONObject(j)
                    val id = reg.getString("id")
                    if (!isValidPresetId(id)) continue
                    val defaultPkgPath = "maps/${countryCode.lowercase(Locale.US)}/$id"
                    val rawPkgPath = reg.optString("packagePath", defaultPkgPath)
                    val safePkgPath = when {
                        isValidPackagePath(rawPkgPath) -> rawPkgPath
                        isValidPackagePath(defaultPkgPath) -> defaultPkgPath
                        else -> "maps/region/$id"
                    }
                    val regionReleaseBase = reg.optString("releaseBaseUrl", "")
                        .trim()
                        .trimEnd('/')
                        .takeIf { it.isNotBlank() && isAllowedCatalogBaseUrl(it) }
                        ?: rootReleaseBase
                    result.add(
                        OfflinePresetRegion(
                            id = id,
                            title = reg.getString("title"),
                            subtitle = reg.optString("subtitle", ""),
                            centerLat = reg.getDouble("centerLat"),
                            centerLon = reg.getDouble("centerLon"),
                            latSpanDeg = reg.optDouble("latSpanDeg", 0.50),
                            lonSpanDeg = reg.optDouble("lonSpanDeg", 0.75),
                            countryCode = countryCode,
                            countryName = countryName,
                            packagePath = safePkgPath,
                            continent = continent,
                            releaseTag = reg.optString("releaseTag", "").takeIf { it.isNotBlank() },
                            assetName = reg.optString("assetName", "").takeIf { it.isNotBlank() },
                            releaseBaseUrl = regionReleaseBase
                        )
                    )
                }
            }
            result
        } catch (_: Exception) {
            null
        }
    }

    internal fun enqueueUniquePreset(
        queue: MutableList<OfflinePresetRegion>,
        currentActiveId: String?,
        preset: OfflinePresetRegion
    ): Boolean {
        if (currentActiveId == preset.id || queue.any { it.id == preset.id }) {
            return false
        }
        queue.add(preset)
        return true
    }

    /**
     * Removes a waiting region from the sequential download queue (does not abort the active one).
     */
    fun removeFromDownloadQueue(presetId: String) {
        synchronized(downloadLock) {
            if (pendingDownloadQueue.removeAll { it.id == presetId }) {
                _queuedRegions.value = pendingDownloadQueue.toList()
            }
        }
    }

    /**
     * Clears all waiting regions from the download queue.
     */
    fun clearDownloadQueue() {
        synchronized(downloadLock) {
            pendingDownloadQueue.clear()
            _queuedRegions.value = emptyList()
        }
    }

    /**
     * Enqueues or starts downloading the selected catalog region ([preset]) with a single tap,
     * preferring single-ZIP bundles from Cloudflare R2 CDN / GitHub Releases with fallback to raw files.
     */
    fun downloadPresetRegion(
        context: Context,
        preset: OfflinePresetRegion
    ) {
        if (!isValidPresetId(preset.id)) return
        val appContext = context.applicationContext
        var startNow = false
        synchronized(downloadLock) {
            if (isDownloading) {
                if (enqueueUniquePreset(pendingDownloadQueue, activeDownloadId, preset)) {
                    _queuedRegions.value = pendingDownloadQueue.toList()
                }
            } else {
                isDownloading = true
                isPackageSyncInFlight = true
                isVectorDownloadInFlight = true
                activeDownloadId = preset.id
                _activeDownloadTitle.value = preset.title
                _downloadError.value = null
                _statusText.value = "DL 0%"
                startNow = true
            }
        }
        if (startNow) {
            startPresetDownloadInternal(appContext, preset)
        }
    }

    private fun startPresetDownloadInternal(
        appContext: Context,
        preset: OfflinePresetRegion
    ) {
        acquireDownloadWifiAndWakeLocks(appContext)
        thread(name = "OffGridGithubPkg_${preset.id}", isDaemon = true) {
            try {
                val baseDir = File(appContext.filesDir, PACKAGES_DIR).apply { if (!exists()) mkdirs() }
                val pkgDir = resolveSafePackageDir(baseDir, preset.id)?.apply {
                    if (!exists()) mkdirs()
                } ?: run {
                    _downloadError.value = "Invalid region package id"
                    return@thread
                }
                val zipResult = downloadReleaseZipPackage(appContext, pkgDir, preset)
                val trailsOk: Boolean
                val contoursImported: Boolean
                if (zipResult != null && (zipResult.trailsOk || zipResult.contoursOk)) {
                    trailsOk = zipResult.trailsOk
                    contoursImported = zipResult.contoursOk
                } else {
                    downloadPackageFile(preset, "region_meta.json") { input ->
                        writeBoundedStreamToFile(input, File(pkgDir, "region_meta.json"), MAX_REGION_META_BYTES)
                    }
                    trailsOk = downloadPackageFile(preset, "kct_trails.geojson.gz") { input ->
                        streamFeatureArrayFromGzip(input, File(pkgDir, TRAILS_FRAGMENT_FILE))
                    }
                    downloadPackageFile(preset, "outdoor_pois.geojson.gz") { input ->
                        streamFeatureArrayFromGzip(input, File(pkgDir, POIS_FRAGMENT_FILE))
                    }
                    contoursImported = downloadPackageFile(preset, "contours_z12.tiles.gz") { input ->
                        ContourTileManager.importTilePackage(appContext, input)
                    }
                }
                if (!contoursImported) {
                    ContourTileManager.downloadContoursForArea(appContext, preset.centerLat, preset.centerLon)
                }
                ContourTileManager.ensureViewportContours(
                    context = appContext,
                    centerLat = lastViewportLat,
                    centerLon = lastViewportLon,
                    zoom = 13.0,
                    allowNetworkFetch = false
                )
                if (!trailsOk && !contoursImported) {
                    _downloadError.value = "Package sync failed – check Wi-Fi"
                }
                if (trailsOk) {
                    TrailTileManager.invalidateIndex(pkgDir)
                    TrailTileManager.ensurePackageIndexed(pkgDir)
                }
                if (File(pkgDir, POIS_FRAGMENT_FILE).exists()) {
                    PoiTileManager.invalidateIndex(pkgDir)
                    PoiTileManager.ensurePackageIndexed(pkgDir)
                }
                invalidateTrailPackages()
                updateTrailsForViewport(appContext, lastViewportLat, lastViewportLon, force = true)
            } finally {
                finishDownloadPart(appContext, packageDone = true)
            }
        }

        // 2. Download the vector tile pyramid on main looper for MapLibre thread safety
        val startVector = {
            downloadCustomBounds(
                context = appContext,
                centerLat = preset.centerLat,
                centerLon = preset.centerLon,
                halfLatSpan = preset.latSpanDeg / 2.0,
                halfLonSpan = preset.lonSpanDeg / 2.0,
                explicitTitle = preset.title,
                presetId = preset.id
            )
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            startVector()
        } else {
            mainHandler.post { startVector() }
        }
    }

    private fun resolveReleaseAssetUrl(repo: String, releaseTag: String, assetName: String): String? {
        if (!SAFE_URL_SEGMENT_REGEX.matches(releaseTag) || releaseTag.contains("..")) return null
        val cached = releaseAssetUrlCache[releaseTag]?.get(assetName)
        if (cached != null) return cached

        val token = BuildConfig.MAPS_GITHUB_TOKEN
        val headers = buildMap {
            put("Accept", "application/vnd.github+json")
            if (token.isNotBlank()) put("Authorization", "Bearer $token")
        }
        val conn = openConnectionWithSafeRedirects(
            initialUrl = "https://api.github.com/repos/$repo/releases/tags/$releaseTag",
            connectTimeoutMs = 10000,
            readTimeoutMs = 15000,
            headers = headers
        ) ?: return null
        return try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.use { readBoundedUtf8Text(it, MAX_CATALOG_JSON_BYTES) } ?: return null
            val assets = JSONObject(body).optJSONArray("assets") ?: return null
            val map = HashMap<String, String>(assets.length())
            for (i in 0 until assets.length()) {
                val obj = assets.getJSONObject(i)
                val name = obj.optString("name", "")
                val apiUrl = obj.optString("url", "")
                if (name.isNotBlank() && isSafeHttpsRedirectUrl(apiUrl)) {
                    map[name] = apiUrl
                }
            }
            releaseAssetUrlCache[releaseTag] = map
            map[assetName]
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun streamZipFromUrl(
        context: Context,
        pkgDir: File,
        downloadUrl: String
    ): ZipExtractResult? = streamZipFromUrlWithImporter(pkgDir, downloadUrl) { contourStream ->
        ContourTileManager.importTilePackage(context, contourStream) > 0
    }

    internal fun streamZipFromUrlWithImporter(
        pkgDir: File,
        downloadUrl: String,
        contourImporter: (InputStream) -> Boolean
    ): ZipExtractResult? {
        val conn = openConnectionWithSafeRedirects(
            initialUrl = downloadUrl,
            connectTimeoutMs = 10000,
            readTimeoutMs = 60000
        ) ?: return null
        return try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { input ->
                extractPackageZip(input, pkgDir, importContours = contourImporter)
            }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun downloadReleaseZipPackage(
        context: Context,
        pkgDir: File,
        preset: OfflinePresetRegion
    ): ZipExtractResult? {
        val cdnDefault = activeCatalogReleaseBaseUrl ?: BuildConfig.MAPS_CDN_BASE_URL
        resolveCdnZipUrl(preset, cdnDefault)?.let { cdnUrl ->
            streamZipFromUrl(context, pkgDir, cdnUrl)?.let { return it }
        }

        val releaseTag = preset.releaseTag ?: return null
        val assetName = preset.assetName ?: "${preset.id}.zip"
        if (!SAFE_URL_SEGMENT_REGEX.matches(releaseTag) || releaseTag.contains("..")) return null
        if (!SAFE_URL_SEGMENT_REGEX.matches(assetName) || assetName.contains("..")) return null
        val repo = BuildConfig.MAPS_GITHUB_REPO.ifBlank { "Koncpa/offgrid-maps-data" }
        val token = BuildConfig.MAPS_GITHUB_TOKEN

        if (token.isBlank()) {
            val publicUrl = "https://github.com/$repo/releases/download/$releaseTag/$assetName"
            return streamZipFromUrl(context, pkgDir, publicUrl)
        }

        val apiUrl = resolveReleaseAssetUrl(repo, releaseTag, assetName) ?: return null
        val streamConn = openConnectionWithSafeRedirects(
            initialUrl = apiUrl,
            connectTimeoutMs = 10000,
            readTimeoutMs = 60000,
            headers = mapOf(
                "Accept" to "application/octet-stream",
                "Authorization" to "Bearer $token"
            )
        ) ?: return null
        return try {
            if (streamConn.responseCode !in 200..299) return null
            streamConn.inputStream.use { input ->
                extractPackageZip(input, pkgDir) { contourStream ->
                    ContourTileManager.importTilePackage(context, contourStream) > 0
                }
            }
        } catch (_: Exception) {
            null
        } finally {
            streamConn.disconnect()
        }
    }

    /**
     * Streams one package file from the map data repository into [consume].
     * @return true when the file was downloaded and processed successfully
     */
    private fun downloadPackageFile(
        preset: OfflinePresetRegion,
        fileName: String,
        consume: (InputStream) -> Unit
    ): Boolean {
        if (!isValidPackagePath(preset.packagePath)) return false
        val repo = BuildConfig.MAPS_GITHUB_REPO.ifBlank { "Koncpa/offgrid-maps-data" }
        val token = BuildConfig.MAPS_GITHUB_TOKEN
        val headers = if (token.isNotBlank()) mapOf("Authorization" to "Bearer $token") else emptyMap()
        val conn = openConnectionWithSafeRedirects(
            initialUrl = "https://raw.githubusercontent.com/$repo/main/${preset.packagePath}/$fileName",
            connectTimeoutMs = 10000,
            readTimeoutMs = 30000,
            headers = headers
        ) ?: return false
        return try {
            if (conn.responseCode !in 200..299) return false
            conn.inputStream.use(consume)
            true
        } catch (_: Exception) {
            false
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Returns the content of the `features` array of a FeatureCollection without parsing it.
     * The package builder always writes `features` as the last key, so the array spans from
     * `"features":[` to the final `]`. Avoiding a full JSON parse keeps memory low on the watch.
     */
    internal fun extractFeatureArray(featureCollection: String): String {
        val marker = "\"features\":["
        val start = featureCollection.indexOf(marker)
        val end = featureCollection.lastIndexOf(']')
        if (start < 0 || end < start + marker.length) return ""
        return featureCollection.substring(start + marker.length, end).trim()
    }

    /** Downloaded trail package: bounds are [north, east, south, west] as in `region_meta.json`. */
    private class TrailPackage(val dir: File, val title: String, val bounds: DoubleArray)

    @Volatile
    private var trailPackages: List<TrailPackage>? = null
    @Volatile
    private var activeTrailKey: String? = null
    @Volatile
    private var lastDispatchedTrailCellKey: String? = null
    @Volatile
    private var lastDispatchedTrailLat: Double = Double.NaN
    @Volatile
    private var lastDispatchedTrailLon: Double = Double.NaN
    private val viewportRequestSeq = AtomicLong(0L)

    internal fun invalidateTrailPackages() {
        trailPackages = null
        activeTrailKey = null
        activePoiKey = null
        lastDispatchedTrailCellKey = null
        lastDispatchedTrailLat = Double.NaN
        lastDispatchedTrailLon = Double.NaN
    }

    internal fun shouldSkipTrailViewportDispatch(
        cellKey: String,
        lat: Double,
        lon: Double,
        lastCellKey: String?,
        lastLat: Double,
        lastLon: Double,
        force: Boolean = false
    ): Boolean {
        if (force || lastCellKey == null || lastCellKey != cellKey || lastLat.isNaN() || lastLon.isNaN()) {
            return false
        }
        // ~330 m lat / ~300 m lon threshold inside the same 16x15 km tile cell avoids waking trailExecutor on 1.5 s GPS ticks
        return kotlin.math.abs(lat - lastLat) < 0.003 && kotlin.math.abs(lon - lastLon) < 0.004
    }

    private fun loadTrailPackages(context: Context): List<TrailPackage> {
        trailPackages?.let { return it }
        val dirs = File(context.filesDir, PACKAGES_DIR).listFiles() ?: emptyArray()
        val loaded = dirs.mapNotNull { dir ->
            try {
                val meta = JSONObject(File(dir, "region_meta.json").readText())
                val b = meta.getJSONArray("bounds")
                TrailPackage(dir, meta.optString("title"), DoubleArray(4) { b.getDouble(it) })
            } catch (_: Exception) {
                null
            }
        }
        trailPackages = loaded
        return loaded
    }

    /**
     * Shows the marked trails and outdoor POIs of every downloaded region that covers the given map position.
     * Both trails and POIs are spatially sliced to the local 3x3 grid around the viewport so having
     * many or huge alpine regions on the watch does not spike native MapLibre heap.
     */
    fun updateTrailsForViewport(context: Context, lat: Double, lon: Double, force: Boolean = false) {
        lastViewportLat = lat
        lastViewportLon = lon
        val inJmk = lat in 48.70..49.50 && lon in 15.90..17.00
        val cellKey = "${TrailTileManager.viewportTileKey(lat, lon)}|$inJmk"
        if (shouldSkipTrailViewportDispatch(
                cellKey = cellKey,
                lat = lat,
                lon = lon,
                lastCellKey = lastDispatchedTrailCellKey,
                lastLat = lastDispatchedTrailLat,
                lastLon = lastDispatchedTrailLon,
                force = force
            )
        ) {
            return
        }
        lastDispatchedTrailCellKey = cellKey
        lastDispatchedTrailLat = lat
        lastDispatchedTrailLon = lon
        val seq = viewportRequestSeq.incrementAndGet()
        val appCtx = context.applicationContext
        trailExecutor.execute {
            refreshActiveViewportOnExecutor(appCtx, lat, lon, seq)
        }
    }

    internal fun refreshActiveViewportOnExecutor(
        context: Context,
        lat: Double,
        lon: Double,
        requestSeq: Long = viewportRequestSeq.get()
    ) {
        val isStale = { requestSeq != viewportRequestSeq.get() }
        if (isStale()) return

        val margin = 0.05
        val visible = loadTrailPackages(context)
            .filter { p ->
                lat <= p.bounds[0] + margin && lat >= p.bounds[2] - margin &&
                    lon <= p.bounds[1] + margin && lon >= p.bounds[3] - margin
            }
            .sortedBy { p ->
                val centerLat = (p.bounds[0] + p.bounds[2]) / 2.0
                val centerLon = (p.bounds[1] + p.bounds[3]) / 2.0
                hypot(lat - centerLat, lon - centerLon)
            }
            .take(3)
        val inJmk = lat in 48.70..49.50 && lon in 15.90..17.00
        val regionKey = visible.joinToString(",") { it.dir.name } + "|jmk=$inJmk"
        val tileKey = "${TrailTileManager.viewportTileKey(lat, lon)}|$regionKey"
        val packageDirs = visible.map { it.dir }

        if (tileKey != activeTrailKey) {
            val loadedTrails = TrailTileManager.loadViewportTrailsGeoJsonOrNull(
                packageDirs = packageDirs,
                lat = lat,
                lon = lon,
                shouldCancel = isStale
            ) ?: return
            if (isStale()) return
            activeTrailKey = tileKey
            _customTrailsGeoJson.value = loadedTrails
        }

        if (tileKey == activePoiKey || isStale()) return

        val extraPoiDirs = if (inJmk) {
            listOf(PoiTileManager.ensureJmkAssetIndexed(context, ASSET_JMK_POIS_FILE))
        } else {
            emptyList()
        }
        val combinedPoisGeoJson = PoiTileManager.loadViewportPoisGeoJson(
            packageDirs = packageDirs,
            lat = lat,
            lon = lon,
            extraTileDirs = extraPoiDirs,
            shouldCancel = isStale
        ) ?: return
        if (isStale()) return

        activePoiKey = tileKey
        _customPoisGeoJson.value = combinedPoisGeoJson
        _activePois.value = parseOutdoorPois(combinedPoisGeoJson)
    }

    private val POI_FEATURE_REGEX = Regex(
        """\"cat\"\s*:\s*\"([^\"]+)\"\s*,\s*\"label\"\s*:\s*\"((?:[^\"\\]|\\.)+)\"[^}]*\}\s*,\s*\"geometry\"\s*:\s*\{\s*\"type\"\s*:\s*\"Point\"\s*,\s*\"coordinates\"\s*:\s*\[\s*([-0-9.]+)\s*,\s*([-0-9.]+)\s*\]"""
    )

    internal fun parseOutdoorPois(featureCollectionJson: String): List<OutdoorPoi> {
        val list = mutableListOf<OutdoorPoi>()
        for (match in POI_FEATURE_REGEX.findAll(featureCollectionJson)) {
            val cat = match.groupValues[1]
            val label = match.groupValues[2].replace("\\\"", "\"")
            val lon = match.groupValues[3].toDoubleOrNull() ?: continue
            val lat = match.groupValues[4].toDoubleOrNull() ?: continue
            if (label.isNotBlank()) {
                list.add(OutdoorPoi(category = cat, label = label, lat = lat, lon = lon))
            }
        }
        return list
    }

    internal fun resolvePackageDirsForDeletion(
        packagesBaseDir: File,
        regionTitle: String,
        rawMetadata: String = "",
        catalogRegions: List<OfflinePresetRegion> = _catalogRegions.value,
        loadedPackageTitles: List<Pair<File, String>> = emptyList()
    ): Set<File> {
        val dirs = LinkedHashSet<File>()
        extractPresetIdFromMetadata(rawMetadata)?.let { presetId ->
            resolveSafePackageDir(packagesBaseDir, presetId)?.takeIf { it.exists() }?.let { dirs.add(it) }
        }
        for (preset in catalogRegions) {
            if (preset.title == regionTitle) {
                resolveSafePackageDir(packagesBaseDir, preset.id)?.takeIf { it.exists() }?.let { dirs.add(it) }
            }
        }
        for ((dir, title) in loadedPackageTitles) {
            if (title == regionTitle && dir.exists()) {
                dirs.add(dir)
            }
        }
        return dirs
    }

    /** Removes the downloaded trail and POI package directory that belongs to a deleted offline region. */
    internal fun deleteTrailPackage(context: Context, regionTitle: String, rawMetadata: String = "") {
        val appCtx = context.applicationContext
        trailExecutor.execute {
            val packagesBaseDir = File(appCtx.filesDir, PACKAGES_DIR)
            val loadedPairs = loadTrailPackages(appCtx).map { it.dir to it.title }
            val targets = resolvePackageDirsForDeletion(
                packagesBaseDir = packagesBaseDir,
                regionTitle = regionTitle,
                rawMetadata = rawMetadata,
                catalogRegions = _catalogRegions.value,
                loadedPackageTitles = loadedPairs
            )
            targets.forEach { it.deleteRecursively() }
            invalidateTrailPackages()
            refreshActiveViewportOnExecutor(appCtx, lastViewportLat, lastViewportLon)
        }
    }

    internal fun computeAdaptiveZoomRange(halfLatSpan: Double, halfLonSpan: Double): Pair<Double, Double> {
        val maxSpan = max(halfLatSpan, halfLonSpan) * 2.0
        return when {
            maxSpan <= 1.8 -> 8.0 to 14.0
            maxSpan <= 4.0 -> 8.0 to 13.0
            maxSpan <= 9.0 -> 7.0 to 12.0
            else -> 6.0 to 11.0
        }
    }

    private fun downloadCustomBounds(
        context: Context,
        centerLat: Double,
        centerLon: Double,
        halfLatSpan: Double,
        halfLonSpan: Double,
        explicitTitle: String,
        presetId: String? = null
    ) {
        val offlineManager = OfflineManager.getInstance(context)
        offlineManager.setOfflineMapboxTileCountLimit(80000L)

        val styleUrl = ensureLocalStyleServerUrl()

        val bounds = LatLngBounds.from(
            (centerLat + halfLatSpan).coerceIn(-85.0, 85.0),
            (centerLon + halfLonSpan).coerceIn(-179.9, 179.9),
            (centerLat - halfLatSpan).coerceIn(-85.0, 85.0),
            (centerLon - halfLonSpan).coerceIn(-179.9, 179.9)
        )

        val (minZoom, maxZoom) = computeAdaptiveZoomRange(halfLatSpan, halfLonSpan)
        val definition = OfflineTilePyramidRegionDefinition(
            styleUrl,
            bounds,
            minZoom,
            maxZoom,
            1.0f
        )

        val metaPrefix = if (presetId != null && isValidPresetId(presetId)) {
            "Preset_$presetId"
        } else {
            "Custom_${"%.2f".format(Locale.US, centerLat)}_${"%.2f".format(Locale.US, centerLon)}"
        }
        val regionMeta = "$metaPrefix|$explicitTitle"
        val metadata = regionMeta.toByteArray(StandardCharsets.UTF_8)

        synchronized(downloadLock) {
            isDownloading = true
            isVectorDownloadInFlight = true
            _activeDownloadTitle.value = explicitTitle
            _statusText.value = "DL 0%"
        }
        MapLibre.setConnected(true)

        offlineManager.createOfflineRegion(
            definition,
            metadata,
            object : OfflineManager.CreateOfflineRegionCallback {
                override fun onCreate(offlineRegion: OfflineRegion) {
                    refreshSavedRegions(context)
                    startRegionDownload(context, offlineRegion)
                }

                override fun onError(error: String) {
                    finishDownloadPart(context, vectorDone = true)
                }
            }
        )
    }

    private fun finishDownloadPart(
        context: Context,
        vectorDone: Boolean = false,
        packageDone: Boolean = false
    ) {
        val appContext = context.applicationContext
        var nextPreset: OfflinePresetRegion? = null
        var hasSavedSnapshot = false
        synchronized(downloadLock) {
            if (vectorDone) isVectorDownloadInFlight = false
            if (packageDone) isPackageSyncInFlight = false
            if (isVectorDownloadInFlight || isPackageSyncInFlight) return

            if (pendingDownloadQueue.isNotEmpty()) {
                val dequeued = pendingDownloadQueue.removeAt(0)
                _queuedRegions.value = pendingDownloadQueue.toList()
                isDownloading = true
                isPackageSyncInFlight = true
                isVectorDownloadInFlight = true
                activeDownloadId = dequeued.id
                _activeDownloadTitle.value = dequeued.title
                _statusText.value = "DL 0%"
                nextPreset = dequeued
            } else {
                isDownloading = false
                activeDownloadId = null
                _activeDownloadTitle.value = null
                hasSavedSnapshot = _savedRegions.value.isNotEmpty()
                _isOfflineReady.value = hasSavedSnapshot
                _statusText.value = if (hasSavedSnapshot) "OFFLINE" else "NO MAP"
            }
        }
        refreshSavedRegions(appContext)
        val presetToStart = nextPreset
        if (presetToStart != null) {
            startPresetDownloadInternal(appContext, presetToStart)
        } else {
            releaseDownloadWifiAndWakeLocks(appContext)
            if (!isUserBrowsingMap && hasSavedSnapshot) {
                MapLibre.setConnected(false)
            }
        }
    }

    /**
     * Keeps the watch Wi-Fi radio awake and bound during active region downloads so Wear OS
     * does not drop Wi-Fi or route large tile transfers over Bluetooth proxy.
     */
    @SuppressLint("MissingPermission")
    private fun acquireDownloadWifiAndWakeLocks(context: Context) {
        val appCtx = context.applicationContext
        synchronized(downloadLock) {
            try {
                if (activeDownloadWakeLock == null) {
                    val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    activeDownloadWakeLock = pm?.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "OffGridMaps:MapDownload"
                    )?.apply { setReferenceCounted(false) }
                }
                if (activeDownloadWakeLock?.isHeld == false) {
                    activeDownloadWakeLock?.acquire(20 * 60 * 1000L)
                }
            } catch (_: Exception) {
            }

            try {
                if (activeWifiLock == null) {
                    val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    activeWifiLock = wm?.createWifiLock(
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                        "OffGridMaps:MapDownload"
                    )?.apply { setReferenceCounted(false) }
                }
                if (activeWifiLock?.isHeld == false) {
                    activeWifiLock?.acquire()
                }
            } catch (_: Exception) {
            }

            if (activeWifiNetworkCallback == null) {
                try {
                    val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                        ?: return
                    val req = NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build()
                    val cb = object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) {
                            synchronized(downloadLock) {
                                if (!isDownloading) return
                                boundWifiNetwork = network
                            }
                            try {
                                cm.bindProcessToNetwork(network)
                            } catch (_: Exception) {
                            }
                        }

                        override fun onLost(network: Network) {
                            val shouldUnbind = synchronized(downloadLock) {
                                if (boundWifiNetwork == network) {
                                    boundWifiNetwork = null
                                    true
                                } else {
                                    false
                                }
                            }
                            if (shouldUnbind) {
                                try {
                                    cm.bindProcessToNetwork(null)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    }
                    activeWifiNetworkCallback = cb
                    cm.requestNetwork(req, cb)
                } catch (_: Exception) {
                    activeWifiNetworkCallback = null
                }
            }
        }
    }

    private fun releaseDownloadWifiAndWakeLocks(context: Context) {
        val appCtx = context.applicationContext
        val cb: ConnectivityManager.NetworkCallback?
        val wifiLock: WifiManager.WifiLock?
        val wakeLock: PowerManager.WakeLock?
        synchronized(downloadLock) {
            cb = activeWifiNetworkCallback
            activeWifiNetworkCallback = null
            boundWifiNetwork = null
            wifiLock = activeWifiLock
            activeWifiLock = null
            wakeLock = activeDownloadWakeLock
            activeDownloadWakeLock = null
        }

        try {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.bindProcessToNetwork(null)
            if (cb != null) cm?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
        try {
            if (wifiLock?.isHeld == true) wifiLock.release()
        } catch (_: Exception) {
        }
        try {
            if (wakeLock?.isHeld == true) wakeLock.release()
        } catch (_: Exception) {
        }
    }

    /**
     * Automatically resolves a human-readable English region title for given coordinates.
     */
    fun resolveCzechRegionTitle(lat: Double, lon: Double): String {
        data class Landmark(val name: String, val lat: Double, val lon: Double, val radiusDeg: Double)
        val landmarks = listOf(
            Landmark("Krkonoše", 50.73, 15.65, 0.30),
            Landmark("Šumava", 49.02, 13.55, 0.40),
            Landmark("Beskydy", 49.50, 18.42, 0.35),
            Landmark("Jeseníky", 50.08, 17.22, 0.35),
            Landmark("Jizera Mountains", 50.83, 15.25, 0.25),
            Landmark("Orlické Mountains", 50.28, 16.40, 0.28),
            Landmark("Ore Mountains", 50.42, 13.05, 0.40),
            Landmark("Bohemian Paradise", 50.55, 15.20, 0.22),
            Landmark("Bohemian Switzerland", 50.88, 14.35, 0.22),
            Landmark("Brdy & Křivoklátsko", 49.75, 13.85, 0.32),
            Landmark("Prague & Surroundings", 50.08, 14.43, 0.32),
            Landmark("Vysočina Region", 49.58, 15.95, 0.40),
            Landmark("South Bohemia", 49.05, 14.48, 0.45),
            Landmark("Plzeň Region", 49.75, 13.35, 0.45),
            Landmark("Hradec Králové Region", 50.15, 15.82, 0.45),
            Landmark("Central Bohemia", 49.95, 14.85, 0.45),
            Landmark("Ústí nad Labem Region", 50.62, 14.05, 0.45),
            Landmark("Olomouc Region", 49.55, 17.25, 0.45),
            Landmark("South Moravia", 49.15, 16.45, 0.45)
        )
        val match = landmarks.minByOrNull { hypot(lat - it.lat, lon - it.lon) }
        if (match != null && hypot(lat - match.lat, lon - match.lon) <= match.radiusDeg) {
            return match.name
        }
        val regionPrefix = if (lon < 15.6) "Bohemia" else "Moravia"
        return "$regionPrefix (${"%.2f".format(Locale.US, lat)}, ${"%.2f".format(Locale.US, lon)})"
    }
}
