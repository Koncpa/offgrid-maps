package cz.offgrid.maps.data.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OfflineRegionHelperTest {

    @Test
    fun parseCatalogJson_readsContinentReleaseTagAndAssetName() {
        val sampleJson = """
            {
              "version": 5,
              "countries": [
                {
                  "countryCode": "JP",
                  "countryName": "Japan – Regions",
                  "continent": "Asia",
                  "regions": [
                    {
                      "id": "jp_hokkaido",
                      "title": "Japan – Hokkaido",
                      "subtitle": "Japanese Alps & regional trails",
                      "centerLat": 43.4,
                      "centerLon": 142.8,
                      "latSpanDeg": 4.2,
                      "lonSpanDeg": 6.4,
                      "packagePath": "maps/jp/jp_hokkaido",
                      "releaseTag": "world-as",
                      "assetName": "jp_hokkaido.zip"
                    }
                  ]
                },
                {
                  "countryCode": "BR",
                  "countryName": "Brazil – Regions",
                  "regions": [
                    {
                      "id": "br_sul",
                      "title": "Brazil – Sul",
                      "centerLat": -27.5,
                      "centerLon": -51.0
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val regions = OfflineRegionHelper.parseCatalogJson(sampleJson)
        assertNotNull(regions)
        assertEquals(2, regions!!.size)

        val jp = regions[0]
        assertEquals("Asia", jp.continent)
        assertEquals("world-as", jp.releaseTag)
        assertEquals("jp_hokkaido.zip", jp.assetName)
        assertEquals("maps/jp/jp_hokkaido", jp.packagePath)

        val br = regions[1]
        assertEquals("South America", br.continent)
        assertNull(br.releaseTag)
        assertNull(br.assetName)
    }

    @Test
    fun extractPackageZip_extractsTrailsPoisMetaAndStreamsContours() {
        val tempDir = Files.createTempDirectory("offgrid_zip_test").toFile()
        try {
            val zipBytes = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    fun addEntry(name: String, raw: ByteArray) {
                        zos.putNextEntry(ZipEntry(name))
                        zos.write(raw)
                        zos.closeEntry()
                    }
                    fun gzipBytes(text: String): ByteArray = ByteArrayOutputStream().use { out ->
                        GZIPOutputStream(out).use { it.write(text.toByteArray()) }
                        out.toByteArray()
                    }
                    addEntry("region_meta.json", """{"id":"jp_hokkaido"}""".toByteArray())
                    addEntry(
                        "kct_trails.geojson.gz",
                        gzipBytes("""{"type":"FeatureCollection","features":[{"type":"Feature","properties":{"colour":"red"}}]}""")
                    )
                    addEntry(
                        "outdoor_pois.geojson.gz",
                        gzipBytes("""{"type":"FeatureCollection","features":[{"type":"Feature","properties":{"cat":"water","label":"Spring"}}]}""")
                    )
                    addEntry("contours_z12.tiles.gz", "dummy-contour-bytes".toByteArray())
                }
                baos.toByteArray()
            }

            var capturedContourSize = 0
            val result = OfflineRegionHelper.extractPackageZip(
                ByteArrayInputStream(zipBytes),
                tempDir
            ) { contourStream ->
                capturedContourSize = contourStream.readBytes().size
                true
            }

            assertTrue(result.trailsOk)
            assertTrue(result.poisOk)
            assertTrue(result.contoursOk)
            assertEquals("dummy-contour-bytes".length, capturedContourSize)
            assertEquals("""{"id":"jp_hokkaido"}""", File(tempDir, "region_meta.json").readText())
            assertTrue(File(tempDir, "trails.features").readText().contains("red"))
            assertTrue(File(tempDir, "pois.features").readText().contains("Spring"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun computeAdaptiveZoomRange_scalesZoomDownForCountrySizedBounds() {
        assertEquals(8.0 to 14.0, OfflineRegionHelper.computeAdaptiveZoomRange(0.4, 0.6))
        assertEquals(8.0 to 13.0, OfflineRegionHelper.computeAdaptiveZoomRange(1.5, 1.8))
        assertEquals(7.0 to 12.0, OfflineRegionHelper.computeAdaptiveZoomRange(3.2, 4.0))
        assertEquals(6.0 to 11.0, OfflineRegionHelper.computeAdaptiveZoomRange(8.0, 12.0))
    }

    @Test
    fun defaultCatalogAsset_parsesAllContinentsAndReleaseTags() {
        val assetFile = File("src/main/assets/default_catalog.json").let {
            if (it.exists()) it else File("app/src/main/assets/default_catalog.json")
        }
        assertTrue("default_catalog.json should exist", assetFile.exists())
        val parsed = OfflineRegionHelper.parseCatalogJson(assetFile.readText())
        assertNotNull(parsed)
        assertTrue("Expected > 400 global regions, got ${parsed!!.size}", parsed.size > 400)
        val continents = parsed.map { it.continent }.toSet()
        assertEquals(
            setOf("Europe", "North America", "South America", "Asia", "Africa", "Australia & Oceania"),
            continents
        )
        assertTrue(parsed.all { !it.releaseTag.isNullOrBlank() && !it.assetName.isNullOrBlank() })
    }

    @Test
    fun resolveCdnZipUrl_prefersCatalogReleaseBaseUrlOverDefault() {
        val sampleJson = """
            {
              "version": 5,
              "releaseBaseUrl": "https://maps.appmanufacture.dev/",
              "countries": [
                {
                  "countryCode": "CZ",
                  "countryName": "Czechia",
                  "regions": [
                    {
                      "id": "jihomoravsky_kraj",
                      "title": "South Moravia",
                      "centerLat": 49.08,
                      "centerLon": 16.58,
                      "releaseTag": "world-eu",
                      "assetName": "jihomoravsky_kraj.zip"
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val region = OfflineRegionHelper.parseCatalogJson(sampleJson)!!.single()
        assertEquals(
            "https://maps.appmanufacture.dev/releases/world-eu/jihomoravsky_kraj.zip",
            OfflineRegionHelper.resolveCdnZipUrl(region, "https://pub-33e873553ed746db815f152b72306952.r2.dev")
        )

        val fallbackRegion = region.copy(releaseBaseUrl = null)
        assertEquals(
            "https://pub-33e873553ed746db815f152b72306952.r2.dev/releases/world-eu/jihomoravsky_kraj.zip",
            OfflineRegionHelper.resolveCdnZipUrl(fallbackRegion, "https://pub-33e873553ed746db815f152b72306952.r2.dev/")
        )
    }

    @Test
    fun enqueueUniquePreset_deduplicatesActiveAndQueuedRegions() {
        val queue = mutableListOf<OfflinePresetRegion>()
        val r1 = OfflinePresetRegion("at_wien", "Vienna", "Austria", 48.2, 16.3)
        val r2 = OfflinePresetRegion("at_niederoesterreich", "Lower Austria", "Austria", 48.1, 15.6)
        val r3 = OfflinePresetRegion("at_steiermark", "Styria", "Austria", 47.1, 15.4)

        assertTrue(!OfflineRegionHelper.enqueueUniquePreset(queue, "at_wien", r1))
        assertTrue(OfflineRegionHelper.enqueueUniquePreset(queue, "at_wien", r2))
        assertTrue(!OfflineRegionHelper.enqueueUniquePreset(queue, "at_wien", r2))
        assertTrue(OfflineRegionHelper.enqueueUniquePreset(queue, "at_wien", r3))
        assertEquals(listOf("at_niederoesterreich", "at_steiermark"), queue.map { it.id })
    }

    @Test
    fun contourTileManager_importTilePackageToDir_parsesValidLinesAndSkipsMalformed() {
        val tempDir = Files.createTempDirectory("offgrid_contours_test").toFile()
        try {
            val payload = listOf(
                "12/2236/1393\t{\"type\":\"Feature\",\"properties\":{\"ele\":450}}",
                "bad_line_without_tab",
                "12/99\tinvalid_tile_key",
                "12/2237/1393\t{\"type\":\"Feature\",\"properties\":{\"ele\":500}}"
            ).joinToString("\n")
            val gzBytes = ByteArrayOutputStream().use { baos ->
                GZIPOutputStream(baos).use { it.write(payload.toByteArray()) }
                baos.toByteArray()
            }

            val count = ContourTileManager.importTilePackageToDir(tempDir, ByteArrayInputStream(gzBytes))
            assertEquals(2, count)
            assertEquals(
                """{"type":"Feature","properties":{"ele":450}}""",
                File(tempDir, "tile_12_2236_1393.features").readText()
            )
            assertEquals(
                """{"type":"Feature","properties":{"ele":500}}""",
                File(tempDir, "tile_12_2237_1393.features").readText()
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun streamZipFromUrlWithImporter_downloadsValidZipAndReturnsNullOn404() {
        val tempDir = Files.createTempDirectory("offgrid_http_zip_test").toFile()
        val server = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        try {
            val zipBytes = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    fun gzipStr(s: String): ByteArray = ByteArrayOutputStream().use { out ->
                        GZIPOutputStream(out).use { it.write(s.toByteArray()) }
                        out.toByteArray()
                    }
                    zos.putNextEntry(ZipEntry("region_meta.json"))
                    zos.write("""{"id":"test_reg"}""".toByteArray())
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("kct_trails.geojson.gz"))
                    zos.write(gzipStr("""{"type":"FeatureCollection","features":[{"type":"Feature","properties":{"colour":"blue"}}]}"""))
                    zos.closeEntry()
                    zos.putNextEntry(ZipEntry("contours_z12.tiles.gz"))
                    zos.write("contour-data".toByteArray())
                    zos.closeEntry()
                }
                baos.toByteArray()
            }
            val serverThread = Thread {
                while (!server.isClosed) {
                    val sock = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    sock.use { client ->
                        val reader = java.io.BufferedReader(java.io.InputStreamReader(client.getInputStream()))
                        val requestLine = reader.readLine() ?: ""
                        while (true) {
                            val hdr = reader.readLine()
                            if (hdr.isNullOrEmpty()) break
                        }
                        val out = client.getOutputStream()
                        if (requestLine.contains("test_reg.zip")) {
                            out.write(
                                "HTTP/1.1 200 OK\r\nContent-Length: ${zipBytes.size}\r\nConnection: close\r\n\r\n".toByteArray()
                            )
                            out.write(zipBytes)
                        } else {
                            out.write(
                                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()
                            )
                        }
                        out.flush()
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val port = server.localPort

            val missingRes = OfflineRegionHelper.streamZipFromUrlWithImporter(
                tempDir,
                "http://127.0.0.1:$port/releases/world-eu/missing.zip"
            ) { true }
            assertNull(missingRes)

            val okRes = OfflineRegionHelper.streamZipFromUrlWithImporter(
                tempDir,
                "http://127.0.0.1:$port/releases/world-eu/test_reg.zip"
            ) { it.readBytes().isNotEmpty() }
            assertNotNull(okRes)
            assertTrue(okRes!!.trailsOk)
            assertTrue(okRes.contoursOk)
            assertTrue(File(tempDir, "trails.features").readText().contains("blue"))
            server.close()
            serverThread.join(1000)
        } finally {
            if (!server.isClosed) server.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun streamFeatureArrayFromGzip_handlesLargeUtf8MultiChunkPayload() {
        val tempDir = Files.createTempDirectory("offgrid_stream_test").toFile()
        try {
            val featureItem = """{"type":"Feature","properties":{"colour":"red","note":"Sněžka – Ötztal"},"geometry":{"type":"LineString","coordinates":[[15.739,50.736],[15.740,50.737]]}}"""
            val largeJson = buildString {
                append("""{"type":"FeatureCollection","features":[  """)
                repeat(450) { idx ->
                    if (idx > 0) append(',')
                    append(featureItem)
                }
                append("""  ]}  """)
            }
            val gzBytes = ByteArrayOutputStream().use { baos ->
                GZIPOutputStream(baos).use { it.write(largeJson.toByteArray(Charsets.UTF_8)) }
                baos.toByteArray()
            }

            val outFile = File(tempDir, "trails.features")
            val ok = OfflineRegionHelper.streamFeatureArrayFromGzip(ByteArrayInputStream(gzBytes), outFile)
            assertTrue(ok)
            val extracted = outFile.readText(Charsets.UTF_8)
            assertTrue(extracted.startsWith("""{"type":"Feature""""))
            assertTrue(extracted.endsWith("]]}}"))
            assertTrue(extracted.contains("Sněžka – Ötztal"))

            val parsed = org.json.JSONObject("""{"type":"FeatureCollection","features":[$extracted]}""")
            assertEquals(450, parsed.getJSONArray("features").length())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun shouldPersistLastKnownCenter_throttlesSmallMovementsUnlessForced() {
        // First write when unset must always persist
        assertTrue(OfflineRegionHelper.shouldPersistLastKnownCenter(Double.NaN, Double.NaN, 49.12, 16.33))
        // Tiny 20 m GPS step must NOT trigger a SharedPreferences flush
        assertEquals(
            false,
            OfflineRegionHelper.shouldPersistLastKnownCenter(49.1200, 16.3300, 49.1202, 16.3302)
        )
        // Movement > ~155 m latitude must trigger flush
        assertTrue(OfflineRegionHelper.shouldPersistLastKnownCenter(49.1200, 16.3300, 49.1216, 16.3300))
        // Explicit force (ON_PAUSE) must always flush even with zero movement
        assertTrue(OfflineRegionHelper.shouldPersistLastKnownCenter(49.1200, 16.3300, 49.1200, 16.3300, force = true))
    }

    @Test
    fun computeAdaptiveZoomRange_scalesDownCleanlyForLargeSpans() {
        assertEquals(8.0 to 14.0, OfflineRegionHelper.computeAdaptiveZoomRange(0.5, 0.8))
        assertEquals(8.0 to 13.0, OfflineRegionHelper.computeAdaptiveZoomRange(1.5, 1.8))
        assertEquals(7.0 to 12.0, OfflineRegionHelper.computeAdaptiveZoomRange(3.0, 4.0))
        assertEquals(6.0 to 11.0, OfflineRegionHelper.computeAdaptiveZoomRange(5.5, 8.0))
    }

    @Test
    fun parseOutdoorPois_handlesNegativeHemisphereBlankLabelsAndEmptyJson() {
        val sample = """{"type":"FeatureCollection","features":[
            {"type":"Feature","properties":{"cat":"shelter","label":"Refugio \"Frey\""},"geometry":{"type":"Point","coordinates":[-71.4882,-41.1986]}},
            {"type":"Feature","properties":{"cat":"water","label":"   "},"geometry":{"type":"Point","coordinates":[-122.4194,37.7749]}}
        ]}"""
        val pois = OfflineRegionHelper.parseOutdoorPois(sample)
        assertEquals(1, pois.size)
        assertEquals("Refugio \"Frey\"", pois[0].label)
        assertEquals(-41.1986, pois[0].lat, 0.0001)
        assertEquals(-71.4882, pois[0].lon, 0.0001)

        assertTrue(OfflineRegionHelper.parseOutdoorPois("""{"type":"FeatureCollection","features":[]}""").isEmpty())
    }

    @Test
    fun streamFeatureArrayFromGzip_handlesEmptyFeaturesMissingMarkerAndCorruptBytes() {
        val tempDir = Files.createTempDirectory("offgrid_gzip_edge").toFile()
        try {
            fun gzip(s: String): ByteArray = ByteArrayOutputStream().use { baos ->
                GZIPOutputStream(baos).use { it.write(s.toByteArray(Charsets.UTF_8)) }
                baos.toByteArray()
            }

            // Empty FeatureCollection -> returns true and writes empty fragment
            val emptyOut = File(tempDir, "empty.features")
            assertTrue(
                OfflineRegionHelper.streamFeatureArrayFromGzip(
                    ByteArrayInputStream(gzip("""{"type":"FeatureCollection","features":[]}""")),
                    emptyOut
                )
            )
            assertEquals("", emptyOut.readText())

            // Valid JSON without "features":[ marker -> returns false
            val noMarkerOut = File(tempDir, "nomarker.features")
            assertEquals(
                false,
                OfflineRegionHelper.streamFeatureArrayFromGzip(
                    ByteArrayInputStream(gzip("""{"type":"Other"}""")),
                    noMarkerOut
                )
            )

            // Corrupt non-GZIP bytes -> returns false safely without throwing
            val corruptOut = File(tempDir, "corrupt.features")
            assertEquals(
                false,
                OfflineRegionHelper.streamFeatureArrayFromGzip(
                    ByteArrayInputStream(byteArrayOf(0x01, 0x02, 0x03, 0x04)),
                    corruptOut
                )
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun securityHardening_rejectsPathTraversalUntrustedUrlsGzipBombsAndOversizedHeaders() {
        val tempDir = Files.createTempDirectory("offgrid_sec_test").toFile()
        try {
            // 1. Preset ID & canonical path confinement
            assertTrue(OfflineRegionHelper.isValidPresetId("cz_jihomoravsky-1"))
            assertEquals(false, OfflineRegionHelper.isValidPresetId("../tracks"))
            assertEquals(false, OfflineRegionHelper.isValidPresetId("a/b"))
            assertEquals(false, OfflineRegionHelper.isValidPresetId("UPPER"))
            assertEquals(false, OfflineRegionHelper.isValidPresetId(""))
            assertNull(OfflineRegionHelper.resolveSafePackageDir(tempDir, "../escape"))
            assertNotNull(OfflineRegionHelper.resolveSafePackageDir(tempDir, "at_tirol"))

            // 2. HTTPS + allowlisted host enforcement for catalog releaseBaseUrl
            assertTrue(OfflineRegionHelper.isAllowedCatalogBaseUrl("https://offgrid-maps-cdn.appmanufacture-dev.workers.dev"))
            assertTrue(OfflineRegionHelper.isAllowedCatalogBaseUrl("https://pub-123.r2.dev"))
            assertTrue(OfflineRegionHelper.isAllowedCatalogBaseUrl("https://maps.appmanufacture.dev"))
            assertTrue(OfflineRegionHelper.isAllowedCatalogBaseUrl("https://github.com/Koncpa/offgrid-maps-data"))
            assertEquals(false, OfflineRegionHelper.isAllowedCatalogBaseUrl("http://offgrid-maps-cdn.appmanufacture-dev.workers.dev"))
            assertEquals(false, OfflineRegionHelper.isAllowedCatalogBaseUrl("https://evil.example.com"))
            assertEquals(false, OfflineRegionHelper.isAllowedCatalogBaseUrl("https://attacker@github.com/repo"))

            // Catalog JSON with malicious preset id & untrusted releaseBaseUrl must drop bad entries/URLs
            val hostileCatalog = """
                {
                  "releaseBaseUrl": "https://evil.example.com",
                  "countries": [{
                    "countryCode": "CZ",
                    "countryName": "Czechia",
                    "regions": [
                      {"id": "../tracks", "title": "Escape", "centerLat": 49.0, "centerLon": 16.0},
                      {"id": "valid_region", "title": "Valid", "centerLat": 49.0, "centerLon": 16.0, "releaseTag": "world-eu", "releaseBaseUrl": "http://insecure.workers.dev"}
                    ]
                  }]
                }
            """.trimIndent()
            val parsed = OfflineRegionHelper.parseCatalogJson(hostileCatalog)!!
            assertEquals(1, parsed.size)
            assertEquals("valid_region", parsed[0].id)
            assertNull("Untrusted releaseBaseUrl must be dropped", parsed[0].releaseBaseUrl)

            // resolveCdnZipUrl rejects path traversal in tag/asset and untrusted hosts
            assertNull(
                OfflineRegionHelper.resolveCdnZipUrl(
                    parsed[0].copy(releaseTag = "../etc"),
                    "https://offgrid-maps-cdn.appmanufacture-dev.workers.dev"
                )
            )
            assertNull(
                OfflineRegionHelper.resolveCdnZipUrl(
                    parsed[0].copy(assetName = "../../evil.zip"),
                    "https://offgrid-maps-cdn.appmanufacture-dev.workers.dev"
                )
            )
            assertNull(
                OfflineRegionHelper.resolveCdnZipUrl(
                    parsed[0],
                    "https://evil.example.com"
                )
            )

            // 3. GZIP decompression bomb guard in streamFeatureArrayFromGzip
            val oversizedJson = """{"type":"FeatureCollection","features":[""" + "\"x\",".repeat(500) + "\"x\"]}"
            val bombGz = ByteArrayOutputStream().use { baos ->
                GZIPOutputStream(baos).use { it.write(oversizedJson.toByteArray(Charsets.UTF_8)) }
                baos.toByteArray()
            }
            val bombOut = File(tempDir, "bomb.features")
            val ok = OfflineRegionHelper.streamFeatureArrayFromGzip(
                ByteArrayInputStream(bombGz),
                bombOut,
                maxDecompressedBytes = 512L
            )
            assertEquals("GZIP exceeding decompressed cap must fail safely", false, ok)
            assertEquals("Partial output file must be deleted when GZIP cap trips", false, bombOut.exists())

            // 4. ContourTileManager strict integer z/x/y validation & GZIP bomb guard
            val hostileContours = listOf(
                "12/../../evil\t{\"type\":\"Feature\"}",
                "12/-1/100\t{\"type\":\"Feature\"}",
                "12/99999/100\t{\"type\":\"Feature\"}",
                "99/0/0\t{\"type\":\"Feature\"}",
                "12/2236/1393\t{\"type\":\"Feature\",\"properties\":{\"ele\":400}}"
            ).joinToString("\n")
            val contoursGz = ByteArrayOutputStream().use { baos ->
                GZIPOutputStream(baos).use { it.write(hostileContours.toByteArray(Charsets.UTF_8)) }
                baos.toByteArray()
            }
            val contourDir = File(tempDir, "contours")
            assertEquals(1, ContourTileManager.importTilePackageToDir(contourDir, ByteArrayInputStream(contoursGz)))
            assertEquals(0, ContourTileManager.importTilePackageToDir(contourDir, ByteArrayInputStream(contoursGz), maxDecompressedBytes = 16L))

            // 5. Bounded localhost HTTP header reader rejects oversized lines
            var threw = false
            try {
                OfflineRegionHelper.readBoundedHeaderLine(
                    ByteArrayInputStream(("X-Long: " + "A".repeat(200) + "\r\n").toByteArray()),
                    maxBytes = 64
                )
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Oversized local HTTP header line must throw", threw)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun bundledAssets_containNoRouteFilesAndCatalogHasUniqueIdsAndValidBounds() {
        val assetsDir = File("src/main/assets").let {
            if (it.exists()) it else File("app/src/main/assets")
        }
        assertTrue("Assets directory must exist", assetsDir.isDirectory)

        val forbiddenExtensions = setOf("gpx", "kml", "fit", "tcx")
        val assetFiles = assetsDir.walkTopDown().filter { it.isFile }.toList()
        for (file in assetFiles) {
            val lowerName = file.name.lowercase()
            assertTrue(
                "Personal/sample route file must never be bundled in assets: ${file.name}",
                file.extension.lowercase() !in forbiddenExtensions &&
                    !lowerName.contains("udoli") &&
                    !lowerName.contains("oslava")
            )
        }

        val catalog = OfflineRegionHelper.parseCatalogJson(File(assetsDir, "default_catalog.json").readText())!!
        val ids = catalog.map { it.id }
        assertEquals("Catalog region IDs must be unique", ids.size, ids.toSet().size)
        for (region in catalog) {
            assertTrue("Invalid lat for ${region.id}: ${region.centerLat}", region.centerLat in -90.0..90.0)
            assertTrue("Invalid lon for ${region.id}: ${region.centerLon}", region.centerLon in -180.0..180.0)
            assertTrue("Blank title for ${region.id}", region.title.isNotBlank())
        }
    }

    @Test
    fun resolveContinent_mapsAllSixContinentsCaseInsensitively() {
        assertEquals("Europe", OfflineRegionHelper.resolveContinent("ch"))
        assertEquals("Europe", OfflineRegionHelper.resolveContinent("CZ"))
        assertEquals("North America", OfflineRegionHelper.resolveContinent("us"))
        assertEquals("South America", OfflineRegionHelper.resolveContinent("AR"))
        assertEquals("Asia", OfflineRegionHelper.resolveContinent("jp"))
        assertEquals("Africa", OfflineRegionHelper.resolveContinent("ZA"))
        assertEquals("Australia & Oceania", OfflineRegionHelper.resolveContinent("nz"))
    }

    @Test
    fun parseCatalogJson_returnsNullOnMalformedOrEmptyCountries() {
        assertNull(OfflineRegionHelper.parseCatalogJson("{not valid json"))
        assertNull(OfflineRegionHelper.parseCatalogJson("{}"))
        assertTrue(OfflineRegionHelper.parseCatalogJson("""{"countries":[]}""").isNullOrEmpty())
    }

    @Test
    fun removeFromDownloadQueue_ignoresMissingIdAndClearEmptiesQueue() {
        OfflineRegionHelper.clearDownloadQueue()
        assertTrue(OfflineRegionHelper.queuedRegions.value.isEmpty())
        OfflineRegionHelper.removeFromDownloadQueue("non_existent_id")
        assertTrue(OfflineRegionHelper.queuedRegions.value.isEmpty())
    }

    @Test
    fun resolvePackageDirsForDeletion_andRedirectAndPackagePathGuards_preventOrphansAndUnsafeUrls() {
        val tempDir = Files.createTempDirectory("offgrid_pkg_del").toFile()
        try {
            val tirolDir = File(tempDir, "at_tirol").apply { mkdirs() }
            val yosemiteDir = File(tempDir, "us_ca_sierra").apply { mkdirs() }
            val catalog = listOf(
                OfflinePresetRegion("at_tirol", "Tyrol", "Alps", 47.26, 11.39, 0.8, 1.2, "AT", "Austria"),
                OfflinePresetRegion("us_ca_sierra", "Sierra Nevada", "Yosemite", 37.74, -119.59, 1.0, 1.2, "US", "USA")
            )

            // 1. Direct Preset_<id>|Title metadata resolves package dir even if region_meta.json had no matching title
            assertEquals("at_tirol", OfflineRegionHelper.extractPresetIdFromMetadata("Preset_at_tirol|Tyrol"))
            assertNull(OfflineRegionHelper.extractPresetIdFromMetadata("Preset_../evil|Bad"))
            assertNull(OfflineRegionHelper.extractPresetIdFromMetadata("Custom_47.26_11.39|Tyrol"))

            val byMeta = OfflineRegionHelper.resolvePackageDirsForDeletion(
                packagesBaseDir = tempDir,
                regionTitle = "Renamed Title",
                rawMetadata = "Preset_at_tirol|Renamed Title",
                catalogRegions = emptyList(),
                loadedPackageTitles = emptyList()
            )
            assertEquals(setOf(tirolDir), byMeta)

            // 2. Legacy saved region without Preset_<id> prefix resolves deterministically via catalog title -> id!
            val byCatalogTitle = OfflineRegionHelper.resolvePackageDirsForDeletion(
                packagesBaseDir = tempDir,
                regionTitle = "Sierra Nevada",
                rawMetadata = "Custom_37.74_-119.59|Sierra Nevada",
                catalogRegions = catalog,
                loadedPackageTitles = emptyList()
            )
            assertEquals(setOf(yosemiteDir), byCatalogTitle)

            // 3. packagePath validation & catalog sanitization
            assertTrue(OfflineRegionHelper.isValidPackagePath("maps/cz/jihomoravsky_kraj"))
            assertEquals(false, OfflineRegionHelper.isValidPackagePath("../secret/repo"))
            assertEquals(false, OfflineRegionHelper.isValidPackagePath("/leading/slash"))
            assertEquals(false, OfflineRegionHelper.isValidPackagePath("trailing/slash/"))
            assertEquals(false, OfflineRegionHelper.isValidPackagePath("maps//double"))

            val traversalCatalog = """
                {
                  "countries": [{
                    "countryCode": "AT",
                    "countryName": "Austria",
                    "regions": [{
                      "id": "at_tirol",
                      "title": "Tyrol",
                      "centerLat": 47.26,
                      "centerLon": 11.39,
                      "packagePath": "../../other_repo/secret"
                    }]
                  }]
                }
            """.trimIndent()
            val sanitizedPreset = OfflineRegionHelper.parseCatalogJson(traversalCatalog)!!.single()
            assertEquals("maps/at/at_tirol", sanitizedPreset.packagePath)

            // 4. GitHub release redirect URL validation (HTTPS only, no private/loopback IPs or credentials)
            assertTrue(OfflineRegionHelper.isSafeHttpsRedirectUrl("https://objects.githubusercontent.com/github-production-release-asset/123?sig=abc"))
            assertEquals(false, OfflineRegionHelper.isSafeHttpsRedirectUrl("http://objects.githubusercontent.com/asset.zip"))
            assertEquals(false, OfflineRegionHelper.isSafeHttpsRedirectUrl("https://127.0.0.1:8080/internal"))
            assertEquals(false, OfflineRegionHelper.isSafeHttpsRedirectUrl("https://169.254.169.254/latest/meta-data"))
            assertEquals(false, OfflineRegionHelper.isSafeHttpsRedirectUrl("https://192.168.1.1/admin"))
            assertEquals(false, OfflineRegionHelper.isSafeHttpsRedirectUrl("https://token@objects.githubusercontent.com/a"))

            // 5. Bounded region_meta.json writer deletes oversized output cleanly
            val metaTarget = File(tempDir, "region_meta.json")
            assertEquals(
                false,
                OfflineRegionHelper.writeBoundedStreamToFile(
                    ByteArrayInputStream(ByteArray(2048) { 'x'.code.toByte() }),
                    metaTarget,
                    maxBytes = 512L
                )
            )
            assertEquals(false, metaTarget.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun zipCapsRedirectBlockingCatalogCooldownAndTrailViewportGuard_workAsExpected() {
        val tempDir = Files.createTempDirectory("offgrid_varb_test").toFile()
        try {
            // 1. RFC 1918 172.16.0.0/12 private IP block
            assertEquals(false, OfflineRegionHelper.isSafeHttpsRedirectUrl("https://172.16.0.1/internal"))
            assertEquals(false, OfflineRegionHelper.isSafeHttpsRedirectUrl("https://172.31.255.254/internal"))
            assertTrue(OfflineRegionHelper.isSafeHttpsRedirectUrl("https://172.15.0.1/public"))
            assertTrue(OfflineRegionHelper.isSafeHttpsRedirectUrl("https://172.32.0.1/public"))

            // 2. ZIP entry count cap & duplicate entry deduplication & compressed byte cap
            fun makeZip(entries: List<Pair<String, ByteArray>>): ByteArray = ByteArrayOutputStream().use { baos ->
                ZipOutputStream(baos).use { zos ->
                    for ((name, data) in entries) {
                        zos.putNextEntry(ZipEntry(name))
                        zos.write(data)
                        zos.closeEntry()
                    }
                }
                baos.toByteArray()
            }
            val manyEntriesZip = makeZip((1..5).map { "extra_$it.txt" to "hi".toByteArray() })
            val tooManyRes = OfflineRegionHelper.extractPackageZip(
                ByteArrayInputStream(manyEntriesZip),
                tempDir,
                maxEntries = 3
            ) { true }
            assertEquals(false, tooManyRes.trailsOk || tooManyRes.poisOk || tooManyRes.contoursOk)

            val rawDupZip = makeZip(
                listOf(
                    "region_meta.json" to """{"title":"First"}""".toByteArray(),
                    "region_meta.jsoX" to """{"title":"SecondOverwrite"}""".toByteArray()
                )
            )
            // Patch placeholder filename byte ('X' -> 'n') in local/central headers to simulate a hostile duplicate-entry ZIP
            val marker = "region_meta.jsoX".toByteArray(Charsets.US_ASCII)
            val dupZip = rawDupZip.copyOf()
            for (i in 0..(dupZip.size - marker.size)) {
                if ((marker.indices).all { dupZip[i + it] == marker[it] }) {
                    dupZip[i + marker.size - 1] = 'n'.code.toByte()
                }
            }
            val dupDir = File(tempDir, "dup").apply { mkdirs() }
            OfflineRegionHelper.extractPackageZip(ByteArrayInputStream(dupZip), dupDir) { false }
            assertEquals("""{"title":"First"}""", File(dupDir, "region_meta.json").readText())

            val bigCapRes = OfflineRegionHelper.extractPackageZip(
                ByteArrayInputStream(dupZip),
                File(tempDir, "cap").apply { mkdirs() },
                maxCompressedBytes = 32L
            ) { true }
            assertEquals(false, bigCapRes.trailsOk || bigCapRes.poisOk || bigCapRes.contoursOk)

            // 3. streamZipFromUrlWithImporter blocks 302 redirect to plaintext/loopback without following it
            val server = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
            val secretHit = java.util.concurrent.atomic.AtomicBoolean(false)
            val port = server.localPort
            val t = Thread {
                repeat(2) {
                    val sock = try {
                        server.accept()
                    } catch (_: Exception) {
                        return@Thread
                    }
                    sock.use { client ->
                        val reader = java.io.BufferedReader(java.io.InputStreamReader(client.getInputStream()))
                        val reqLine = reader.readLine().orEmpty()
                        while (!reader.readLine().isNullOrEmpty()) Unit
                        if (reqLine.contains("/secret")) secretHit.set(true)
                        val out = client.getOutputStream()
                        out.write(
                            ("HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:$port/secret.zip\r\n" +
                                "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray()
                        )
                        out.flush()
                    }
                }
            }.apply { isDaemon = true; start() }
            try {
                val res = OfflineRegionHelper.streamZipFromUrlWithImporter(
                    tempDir,
                    "http://127.0.0.1:$port/start.zip"
                ) { true }
                assertNull("Unsafe redirect target must be rejected", res)
                assertEquals("Redirect target must never be requested", false, secretHit.get())
            } finally {
                server.close()
                t.join(1000)
            }

            // 4. Catalog sync cooldown (15 min after success, 60 s after failure)
            assertTrue(OfflineRegionHelper.shouldStartRemoteCatalogSync(0L, false, 100L))
            assertEquals(false, OfflineRegionHelper.shouldStartRemoteCatalogSync(1000L, true, 1000L + 60_000L))
            assertTrue(OfflineRegionHelper.shouldStartRemoteCatalogSync(1000L, true, 1000L + OfflineRegionHelper.CATALOG_SYNC_COOLDOWN_MS))
            assertEquals(false, OfflineRegionHelper.shouldStartRemoteCatalogSync(1000L, false, 1000L + 10_000L))
            assertTrue(OfflineRegionHelper.shouldStartRemoteCatalogSync(1000L, false, 1000L + OfflineRegionHelper.CATALOG_SYNC_RETRY_COOLDOWN_MS))
            assertTrue(OfflineRegionHelper.shouldStartRemoteCatalogSync(1000L, true, 1001L, force = true))

            // 5. Trail viewport dispatch guard skips tiny GPS ticks, dispatches on >300m move / cell change / force
            assertEquals(false, OfflineRegionHelper.shouldSkipTrailViewportDispatch("c1|false", 49.0, 16.0, null, Double.NaN, Double.NaN))
            assertTrue(OfflineRegionHelper.shouldSkipTrailViewportDispatch("c1|false", 49.0002, 16.0002, "c1|false", 49.0, 16.0))
            assertEquals(false, OfflineRegionHelper.shouldSkipTrailViewportDispatch("c1|false", 49.004, 16.0, "c1|false", 49.0, 16.0))
            assertEquals(false, OfflineRegionHelper.shouldSkipTrailViewportDispatch("c2|false", 49.0, 16.0, "c1|false", 49.0, 16.0))
            assertEquals(false, OfflineRegionHelper.shouldSkipTrailViewportDispatch("c1|true", 49.0, 16.0, "c1|false", 49.0, 16.0))
            assertEquals(false, OfflineRegionHelper.shouldSkipTrailViewportDispatch("c1|false", 49.0, 16.0, "c1|false", 49.0, 16.0, force = true))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
