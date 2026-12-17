package cz.offgrid.maps.data.tracking

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import cz.offgrid.maps.domain.model.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GpxExporterTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        TrackingManager.clearTrack()
        File(context.filesDir, "tracks").deleteRecursively()
    }

    @Test
    fun buildGpxXml_andParseGpxContent_roundTripPreservesNegativeHemisphereAndElevation() {
        val original = listOf(
            TrackPoint(-41.1335, -71.3103, altitudeMeters = 1420.5, timestampMillis = 1_700_000_000_000L),
            TrackPoint(-41.1350, -71.3125, altitudeMeters = null, timestampMillis = 1_700_000_010_000L),
            TrackPoint(47.8712, 13.8351, altitudeMeters = 1691.0, timestampMillis = 1_700_000_020_000L)
        )

        val xml = GpxExporter.buildGpxXml("Patagonia & <Traunstein> \"Loop\"", original)
        assertTrue(xml.contains("<name>Patagonia &amp; &lt;Traunstein&gt; &quot;Loop&quot;</name>"))

        val parsed = GpxExporter.parseGpxContent(xml)
        assertEquals(3, parsed.size)
        assertEquals(-41.1335, parsed[0].latitude, 0.0001)
        assertEquals(-71.3103, parsed[0].longitude, 0.0001)
        assertEquals(1420.5, parsed[0].altitudeMeters!!, 0.1)
        assertNull(parsed[1].altitudeMeters)
        assertEquals(1691.0, parsed[2].altitudeMeters!!, 0.1)
    }

    @Test
    fun parseGpxContent_handlesSelfClosingReversedAttributesAndMalformedXml() {
        val mixedXml = """
            <gpx version="1.1">
              <trk><trkseg>
                <trkpt lon="-122.4194" lat="37.7749"/>
                <rtept
                    lon='-105.6438'
                    lat='40.2549'>
                  <ele>4345.2</ele>
                </rtept>
                <trkpt lat="invalid" lon="16.0"/>
              </trkseg></trk>
            </gpx>
        """.trimIndent()

        val parsed = GpxExporter.parseGpxContent(mixedXml)
        assertEquals(2, parsed.size)
        assertEquals(37.7749, parsed[0].latitude, 0.0001)
        assertEquals(-122.4194, parsed[0].longitude, 0.0001)
        assertNull(parsed[0].altitudeMeters)
        assertEquals(40.2549, parsed[1].latitude, 0.0001)
        assertEquals(-105.6438, parsed[1].longitude, 0.0001)
        assertEquals(4345.2, parsed[1].altitudeMeters!!, 0.1)

        assertTrue(GpxExporter.parseGpxContent("").isEmpty())
        assertTrue(GpxExporter.parseGpxContent("<broken><not-gpx").isEmpty())
    }

    @Test
    fun saveRecoveryCheckpoint_andRecoverUnfinishedTrack_recoversAfterCrashAndRespectsActiveTracking() {
        val points = listOf(
            TrackPoint(49.1200, 16.3300, altitudeMeters = 310.0, timestampMillis = 1_700_000_000_000L),
            TrackPoint(49.1240, 16.3350, altitudeMeters = 365.0, timestampMillis = 1_700_000_060_000L)
        )
        GpxExporter.saveRecoveryCheckpoint(context, points)

        val tracksDir = File(context.filesDir, "tracks")
        val recoveryFile = File(tracksDir, ".active_recovery.gpx")
        assertTrue("Recovery checkpoint must exist on disk", recoveryFile.exists())
        assertFalse("Temp checkpoint file must be renamed/cleaned", File(tracksDir, ".active_recovery.gpx.tmp").exists())

        // Must NOT recover while tracking is currently active
        TrackingManager.setTrackingActive(true)
        assertNull(GpxExporter.recoverUnfinishedTrackIfAny(context))
        assertTrue(recoveryFile.exists())

        // Once tracking is inactive (simulating restart after battery loss), promote checkpoint to permanent GPX
        TrackingManager.setTrackingActive(false)
        val recovered = GpxExporter.recoverUnfinishedTrackIfAny(context)
        assertNotNull(recovered)
        assertTrue(recovered!!.name.startsWith("recovered_"))
        assertFalse("Original hidden recovery file must be removed after promotion", recoveryFile.exists())
        assertEquals(2, GpxExporter.parseGpxFile(recovered).size)
    }

    @Test
    fun saveTrackToGpx_listSavedGpxFiles_andDeleteGpxFile_fullLifecycle() {
        val pts = listOf(
            TrackPoint(48.8700, 16.6500, altitudeMeters = 410.0, timestampMillis = 1_700_000_000_000L),
            TrackPoint(48.8750, 16.6550, altitudeMeters = 550.0, timestampMillis = 1_700_000_120_000L)
        )
        val saved = GpxExporter.saveTrackToGpx(context, pts, prefix = "palava")
        assertNotNull(saved)
        assertTrue(saved!!.exists())

        val listed = GpxExporter.listSavedGpxFiles(context)
        assertTrue("Saved track must appear in listed GPX files", listed.any { it.name == saved.name })
        assertTrue("Hidden checkpoint files must never be listed", listed.none { it.name.startsWith(".") })

        assertTrue(GpxExporter.deleteGpxFile(saved))
        assertFalse(saved.exists())
        assertFalse(GpxExporter.listSavedGpxFiles(context).any { it.name == saved.name })
    }

    @Test
    fun importGpxFromUri_importsValidFileSanitizesNameAndRejectsInvalidXml() {
        val cacheDir = context.cacheDir
        val validSource = File(cacheDir, "Sněžka (2026) #1!.gpx").apply {
            writeText(
                """<gpx version="1.1"><trk><trkseg><trkpt lat="50.7360" lon="15.7397"><ele>1603</ele></trkpt></trkseg></trk></gpx>"""
            )
        }
        val imported = GpxExporter.importGpxFromUri(context, Uri.fromFile(validSource))
        assertNotNull(imported)
        assertTrue(imported!!.exists())
        assertFalse("Unsafe characters must be sanitized from filename", imported.name.contains("#"))
        assertFalse("Unsafe characters must be sanitized from filename", imported.name.contains("!"))
        assertTrue("Czech diacritics should be preserved", imported.name.contains("Sněžka"))
        assertEquals(1, GpxExporter.parseGpxFile(imported).size)

        val invalidSource = File(cacheDir, "not_a_track.gpx").apply {
            writeText("hello world without any track points")
        }
        assertNull("Invalid GPX without coordinates must be rejected", GpxExporter.importGpxFromUri(context, Uri.fromFile(invalidSource)))
    }

    @Test
    fun summarizeGpxFile_computesDistanceAndPositiveAscentFromDisk() {
        val pts = listOf(
            TrackPoint(49.0000, 16.0000, altitudeMeters = 300.0, timestampMillis = 1_700_000_000_000L),
            TrackPoint(49.0090, 16.0000, altitudeMeters = 420.0, timestampMillis = 1_700_000_060_000L),
            TrackPoint(49.0180, 16.0000, altitudeMeters = 380.0, timestampMillis = 1_700_000_120_000L)
        )
        val saved = GpxExporter.saveTrackToGpx(context, pts, prefix = "sum")!!
        val summary = GpxExporter.summarizeGpxFile(saved)
        assertEquals(3, summary.pointCount)
        assertEquals(2.0, summary.distanceKm, 0.05)
        assertEquals("Only positive elevation gains should count toward ascent", 120, summary.ascentMeters)
    }

    @Test
    fun syncExternalGpxDirectories_autoImportsExternalTracksAndHonorsDeletedTombstone() {
        val extTracksDir = context.getExternalFilesDir("tracks")!!
        extTracksDir.mkdirs()
        val externalGpx = File(extTracksDir, "beskydy_ext.gpx").apply {
            writeText("""<gpx version="1.1"><trk><trkseg><trkpt lat="49.5460" lon="18.4470"><ele>1323</ele></trkpt></trkseg></trk></gpx>""")
        }
        try {
            val firstList = GpxExporter.listSavedGpxFiles(context)
            val synced = firstList.firstOrNull { it.name == "beskydy_ext.gpx" }
            assertNotNull("External GPX in external files/tracks must auto-import", synced)

            // Deleting must record tombstone so subsequent listSavedGpxFiles does NOT re-import it
            assertTrue(GpxExporter.deleteGpxFile(synced!!))
            val secondList = GpxExporter.listSavedGpxFiles(context)
            assertFalse("Deleted external track must not be re-imported", secondList.any { it.name == "beskydy_ext.gpx" })
        } finally {
            externalGpx.delete()
        }
    }

    @Test
    fun exportAndShareHelpers_handleMissingFilesAndSystemShareSheet() {
        val missing = File(context.filesDir, "tracks/does_not_exist.gpx")
        assertFalse(GpxExporter.exportGpxBackup(context, missing))
        assertFalse(GpxExporter.hasShareTarget(context, missing))
        assertFalse(GpxExporter.launchSystemShareIfAvailable(context, missing))
        assertFalse(GpxExporter.shareAndExportGpxFile(context, missing))

        val saved = GpxExporter.saveTrackToGpx(
            context,
            listOf(TrackPoint(49.12, 16.33, 310.0, 1_700_000_000_000L)),
            prefix = "share"
        )!!
        // Without a registered external ACTION_SEND receiver, hasShareTarget & launch return false safely
        assertFalse(GpxExporter.hasShareTarget(context, saved))
        assertFalse(GpxExporter.launchSystemShareIfAvailable(context, saved))
        // Empty track save returns null safely
        assertNull(GpxExporter.saveTrackToGpx(context, emptyList()))
    }

    @Test
    fun importGpxFromUri_enforcesSizeCapAndAvoidsOverwritingExistingTracks() {
        val cacheDir = context.cacheDir
        val smallXml = """<gpx version="1.1"><trk><trkseg><trkpt lat="49.12" lon="16.33"><ele>320.0</ele></trkpt></trkseg></trk></gpx>"""
        val srcFile = File(cacheDir, "palava_loop.gpx").apply { writeText(smallXml) }

        // Exceeding maxBytes must be rejected cleanly
        assertNull(
            "Oversized GPX exceeding maxBytes cap must be rejected",
            GpxExporter.importGpxFromUri(context, Uri.fromFile(srcFile), maxBytes = 64L)
        )

        // First import saves palava_loop.gpx; second import must save palava_loop_2.gpx without overwriting
        val first = GpxExporter.importGpxFromUri(context, Uri.fromFile(srcFile))
        assertNotNull(first)
        assertEquals("palava_loop.gpx", first!!.name)

        val secondXml = """<gpx version="1.1"><trk><trkseg><trkpt lat="50.00" lon="15.00"><ele>500.0</ele></trkpt></trkseg></trk></gpx>"""
        srcFile.writeText(secondXml)
        val second = GpxExporter.importGpxFromUri(context, Uri.fromFile(srcFile))
        assertNotNull(second)
        assertEquals("palava_loop_2.gpx", second!!.name)
        assertEquals("First saved file must remain untouched", 49.12, GpxExporter.parseGpxFile(first).first().latitude, 0.001)
        assertEquals("Second imported file must hold new route", 50.00, GpxExporter.parseGpxFile(second).first().latitude, 0.001)
    }

    @Test
    fun parseGpxContent_isXxeSafeRejectsInvalidBoundsAndResistsMalformedBacktrackingInput() {
        // 1. XXE / DOCTYPE payload must be rejected outright without expanding external entities
        val xxePayload = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE gpx [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
            <gpx version="1.1"><trk><trkseg>
              <trkpt lat="49.12" lon="16.33"><ele>&xxe;</ele></trkpt>
            </trkseg></trk></gpx>
        """.trimIndent()
        assertTrue("DOCTYPE/XXE XML payload must be rejected cleanly", GpxExporter.parseGpxContent(xxePayload).isEmpty())

        // 2. Out-of-range coordinates (lat > 90 / lon > 180) must be filtered while keeping valid points
        val boundsPayload = """
            <gpx version="1.1"><trk><trkseg>
              <trkpt lat="49.12" lon="16.33"><ele>320.5</ele></trkpt>
              <trkpt lat="95.0" lon="16.33"/>
              <trkpt lat="49.13" lon="190.0"/>
            </trkseg></trk></gpx>
        """.trimIndent()
        val parsed = GpxExporter.parseGpxContent(boundsPayload)
        assertEquals("Only valid coordinate point should survive; out-of-range lat/lon rejected", 1, parsed.size)
        assertEquals(320.5, parsed[0].altitudeMeters!!, 0.01)

        // 2. Malformed unclosed <trkpt> spam (ReDoS pattern for backtracking regexes) must finish quickly
        val redosSpam = "<gpx><trk><trkseg>" + "<trkpt lat=\"49.1\" lon=\"16.3\">".repeat(2000)
        val t0 = System.nanoTime()
        val spamResult = GpxExporter.parseGpxContent(redosSpam)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Streaming parser must handle malformed spam in < 500 ms (took ${elapsedMs}ms)", elapsedMs < 500L)
        assertTrue(spamResult.isEmpty())

        // 3. Zero-allocation fixed-1-decimal formatter verification
        val sb = StringBuilder()
        GpxExporter.appendFixed1Decimal(sb, 1420.54)
        assertEquals("1420.5", sb.toString())
        sb.setLength(0)
        GpxExporter.appendFixed1Decimal(sb, -12.36)
        assertEquals("-12.4", sb.toString())
        sb.setLength(0)
        GpxExporter.appendFixed1Decimal(sb, -0.02)
        assertEquals("0.0", sb.toString())
    }

    @Test
    fun listSavedGpxFiles_doesNotSeedSampleTrack_andRemovesLegacySeededSample() {
        val tracksDir = File(context.filesDir, "tracks").apply {
            deleteRecursively()
            mkdirs()
        }

        // Fresh install must remain completely empty (no bundled sample GPX routes)
        assertTrue(GpxExporter.listSavedGpxFiles(context).isEmpty())

        // Simulate upgrade from v1.1.0 with legacy seeded marker + sample track + user's own route
        tracksDir.deleteRecursively()
        tracksDir.mkdirs()
        File(tracksDir, ".sample_seeded_v5").writeText("1")
        File(tracksDir, "Udoli_Oslava.gpx").writeText("<gpx version=\"1.1\"/>")
        File(tracksDir, "my_alpine_hike.gpx").writeText("<gpx version=\"1.1\"/>")

        val afterUpgrade = GpxExporter.listSavedGpxFiles(context)
        assertEquals(listOf("my_alpine_hike.gpx"), afterUpgrade.map { it.name })
        assertFalse(File(tracksDir, ".sample_seeded_v5").exists())
    }

    @Test
    fun isSafeImportUri_blocksPrivateAppStorageAndSelfFileProviderWhileAllowingCacheAndExternalContent() {
        val privateTrack = File(File(context.filesDir, "tracks").apply { mkdirs() }, "secret.gpx").apply {
            writeText("""<gpx version="1.1"><trk><trkseg><trkpt lat="49.0" lon="16.0"/></trkseg></trk></gpx>""")
        }
        val dataDir = context.applicationInfo.dataDir?.let { File(it) } ?: context.filesDir.parentFile!!
        val sharedPrefsFile = File(File(dataDir, "shared_prefs").apply { mkdirs() }, "prefs.xml").apply {
            writeText("<map/>")
        }
        val dbFile = File(File(dataDir, "databases").apply { mkdirs() }, "mbgl-offline.db").apply {
            writeText("sqlite")
        }

        assertFalse("Private filesDir URI must be blocked", GpxExporter.isSafeImportUri(context, Uri.fromFile(privateTrack)))
        assertNull(GpxExporter.importGpxFromUri(context, Uri.fromFile(privateTrack)))
        assertFalse("shared_prefs URI must be blocked", GpxExporter.isSafeImportUri(context, Uri.fromFile(sharedPrefsFile)))
        assertFalse("databases URI must be blocked", GpxExporter.isSafeImportUri(context, Uri.fromFile(dbFile)))
        assertFalse(
            "Self FileProvider loopback URI must be blocked",
            GpxExporter.isSafeImportUri(context, Uri.parse("content://${context.packageName}.fileprovider/gpx_tracks/secret.gpx"))
        )
        assertFalse(
            "Remote HTTP/HTTPS scheme must be blocked in GPX URI importer",
            GpxExporter.isSafeImportUri(context, Uri.parse("https://evil.example.com/route.gpx"))
        )

        val externalProviderUri = Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2Froute.gpx")
        assertTrue("External storage DocumentProvider URI must be allowed", GpxExporter.isSafeImportUri(context, externalProviderUri))
    }

    @Test
    fun saveTrackToGpx_neverOverwritesRapidConsecutiveSaves_andParseFiltersNonFiniteElevation() {
        val pts1 = listOf(TrackPoint(46.0207, 7.7491, altitudeMeters = 1620.0, timestampMillis = 1_700_000_000_000L))
        val pts2 = listOf(TrackPoint(46.0300, 7.7600, altitudeMeters = 1850.0, timestampMillis = 1_700_000_010_000L))

        val first = GpxExporter.saveTrackToGpx(context, pts1, prefix = "rapid")
        val second = GpxExporter.saveTrackToGpx(context, pts2, prefix = "rapid")
        assertNotNull(first)
        assertNotNull(second)
        assertTrue("Two rapid saves in the same second must receive distinct filenames", first!!.name != second!!.name)
        assertTrue(first.exists() && second.exists())

        // Non-finite <ele> values (NaN / Infinity) must be sanitized to null so they cannot poison ascent math
        val nonFiniteXml = """
            <gpx version="1.1"><trk><trkseg>
              <trkpt lat="46.02" lon="7.75"><ele>NaN</ele></trkpt>
              <trkpt lat="46.03" lon="7.76"><ele>Infinity</ele></trkpt>
              <trkpt lat="46.04" lon="7.77"><ele>2150.4</ele></trkpt>
            </trkseg></trk></gpx>
        """.trimIndent()
        val parsed = GpxExporter.parseGpxContent(nonFiniteXml)
        assertEquals(3, parsed.size)
        assertNull(parsed[0].altitudeMeters)
        assertNull(parsed[1].altitudeMeters)
        assertEquals(2150.4, parsed[2].altitudeMeters!!, 0.01)

        // Corrupt external .gpx files without valid coordinates must NOT be auto-copied into internal tracksDir
        val extTracksDir = context.getExternalFilesDir("tracks")!!.apply { mkdirs() }
        val corruptExternal = File(extTracksDir, "corrupt_junk.gpx").apply {
            writeText("not valid xml at all")
        }
        val hiddenExternal = File(extTracksDir, "._macos_appledouble.gpx").apply {
            writeText("""<gpx version="1.1"><trk><trkseg><trkpt lat="46.02" lon="7.75"/></trkseg></trk></gpx>""")
        }
        try {
            val listed = GpxExporter.listSavedGpxFiles(context)
            assertFalse("Corrupt external .gpx file must be skipped during sync", listed.any { it.name == "corrupt_junk.gpx" })
            assertFalse("Hidden dotfile .gpx must be skipped during sync", listed.any { it.name == "._macos_appledouble.gpx" })
            assertFalse(
                "Hidden dotfile must not be copied into internal tracksDir",
                File(File(context.filesDir, "tracks"), "._macos_appledouble.gpx").exists()
            )
        } finally {
            corruptExternal.delete()
            hiddenExternal.delete()
        }
    }
}

