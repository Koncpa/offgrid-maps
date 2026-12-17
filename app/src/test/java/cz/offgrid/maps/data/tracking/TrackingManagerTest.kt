package cz.offgrid.maps.data.tracking

import cz.offgrid.maps.domain.model.TrackPoint
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class TrackingManagerTest {

    @Before
    fun setup() {
        TrackingManager.clearTrack()
        TrackingManager.setTrackingActive(false)
    }

    @Test
    fun calculateDistanceMeters_samePoint_returnsZero() {
        val distance = TrackingManager.calculateDistanceMeters(
            50.0755, 14.4378,
            50.0755, 14.4378
        )
        assertEquals(0.0, distance, 0.001)
    }

    @Test
    fun calculateDistanceMeters_knownLocations_calculatesAccurately() {
        // Old Town Square (50.0875, 14.4214) -> Charles Bridge (50.0865, 14.4114)
        // Straight-line distance is ~719 meters
        val distance = TrackingManager.calculateDistanceMeters(
            50.0875, 14.4214,
            50.0865, 14.4114
        )
        assertEquals(719.0, distance, 15.0)
    }

    @Test
    fun addPoint_whenTrackingActive_accumulatesDistanceAndStoresPoints() {
        TrackingManager.setTrackingActive(true)

        val point1 = TrackPoint(50.0875, 14.4214)
        val point2 = TrackPoint(50.0865, 14.4114)

        TrackingManager.addPoint(point1)
        assertEquals(1, TrackingManager.trackPoints.value.size)
        assertEquals(0.0, TrackingManager.totalDistanceMeters.value, 0.001)

        TrackingManager.addPoint(point2)
        assertEquals(2, TrackingManager.trackPoints.value.size)
        assertTrue(TrackingManager.totalDistanceMeters.value > 700.0)
    }

    @Test
    fun addPoint_whenTrackingInactive_updatesLocationOnly() {
        TrackingManager.setTrackingActive(false)

        val point = TrackPoint(50.0875, 14.4214)
        TrackingManager.addPoint(point)

        assertEquals(0, TrackingManager.trackPoints.value.size)
        assertEquals(0.0, TrackingManager.totalDistanceMeters.value, 0.001)
        assertEquals(point, TrackingManager.currentLocation.value)
    }

    @Test
    fun clearTrack_resetsPointsAndDistance() {
        TrackingManager.setTrackingActive(true)
        TrackingManager.addPoint(TrackPoint(50.0, 14.0))
        TrackingManager.addPoint(TrackPoint(50.1, 14.1))

        assertTrue(TrackingManager.trackPoints.value.isNotEmpty())
        assertTrue(TrackingManager.totalDistanceMeters.value > 0.0)

        TrackingManager.clearTrack()
        assertEquals(0, TrackingManager.trackPoints.value.size)
        assertEquals(0.0, TrackingManager.totalDistanceMeters.value, 0.0)
    }

    @Test
    fun updateAltitude_accumulatesAscentWithHysteresis() {
        TrackingManager.setTrackingActive(true)
        TrackingManager.updateAltitude(250.0, isBarometric = true)
        // Sensor noise of 1.5 m below the 3 m threshold is ignored
        TrackingManager.updateAltitude(251.5, isBarometric = true)
        assertEquals(0.0, TrackingManager.totalAscentMeters.value, 0.01)

        // Climb of 6 m above reference 250 m is accumulated
        TrackingManager.updateAltitude(256.0, isBarometric = true)
        assertEquals(6.0, TrackingManager.totalAscentMeters.value, 0.01)
    }

    @Test
    fun setTrackingActiveFalse_clearsLiveTrackPointsAndSessionCounters() {
        TrackingManager.setTrackingActive(true)
        TrackingManager.addPoint(TrackPoint(49.1246, 16.3353, accuracyMeters = 4.0f))
        TrackingManager.addPoint(TrackPoint(49.1268, 16.3321, accuracyMeters = 4.0f))
        TrackingManager.updateAltitude(250.0, isBarometric = true)
        TrackingManager.updateAltitude(258.0, isBarometric = true)

        assertTrue(TrackingManager.trackPoints.value.size >= 2)
        assertTrue(TrackingManager.totalDistanceMeters.value > 0.0)
        assertEquals(8.0, TrackingManager.totalAscentMeters.value, 0.01)

        TrackingManager.setTrackingActive(false)

        assertFalse(TrackingManager.isTracking.value)
        assertTrue(TrackingManager.trackPoints.value.isEmpty())
        assertEquals(0.0, TrackingManager.totalDistanceMeters.value, 0.001)
        assertEquals(0.0, TrackingManager.totalAscentMeters.value, 0.001)
    }

    @Test
    fun applyAltitudeCalibration_doesNotInflateAscentAndPreservesPartialClimb() {
        TrackingManager.setTrackingActive(true)
        // Baseline 300 m, walk +2 m (below 3 m hysteresis threshold)
        TrackingManager.applyAltitudeCalibration(300.0)
        TrackingManager.updateAltitude(302.0, isBarometric = true)
        assertEquals(0.0, TrackingManager.totalAscentMeters.value, 0.01)

        // Sudden +45 m GPS calibration shift must NOT count as climbed meters
        TrackingManager.applyAltitudeCalibration(altitudeMeters = 347.0, shiftMeters = 45.0)
        assertEquals(347.0, TrackingManager.currentAltitudeMeters.value!!, 0.01)
        assertEquals(0.0, TrackingManager.totalAscentMeters.value, 0.01)

        // Walking 1.5 m further reaches total +3.5 m above shifted baseline (345 m -> 348.5 m)
        TrackingManager.updateAltitude(348.5, isBarometric = true)
        assertEquals(3.5, TrackingManager.totalAscentMeters.value, 0.01)
    }

    @Test
    fun addPoint_withPlannedRoute_detectsOffRouteOver60Meters() {
        val route = listOf(
            TrackPoint(49.1246, 16.3353),
            TrackPoint(49.1268, 16.3321)
        )
        TrackingManager.setPlannedRoute("Oslavany loop", route)

        // Point directly on the route
        TrackingManager.addPoint(TrackPoint(49.1246, 16.3353))
        assertFalse(TrackingManager.isOffRoute.value)

        // Point ~300 m away from the route
        TrackingManager.addPoint(TrackPoint(49.1200, 16.3400))
        assertTrue(TrackingManager.isOffRoute.value)
    }

    @Test
    fun addPoint_ignoresInaccurateFixOver10mWhenStrictSatelliteFixExists() {
        val now = 1_700_000_000_000L
        // Accurate satellite fix (4.5 m <= 10 m)
        val haldaGpsPoint = TrackPoint(
            latitude = 49.1565,
            longitude = 16.3510,
            timestampMillis = now,
            accuracyMeters = 4.5f
        )
        TrackingManager.addPoint(haldaGpsPoint)
        assertEquals(49.1565, TrackingManager.currentLocation.value!!.latitude, 0.0001)

        // 5 seconds later, a less accurate estimate arrives (12.5 m > 10 m from a shielded pocket)
        val imprecisePocketOrNetworkPoint = TrackPoint(
            latitude = 49.1607,
            longitude = 16.3444,
            timestampMillis = now + 5_000L,
            accuracyMeters = 12.5f
        )
        TrackingManager.addPoint(imprecisePocketOrNetworkPoint)

        // Short-term guard keeps the accurate satellite fix
        assertEquals(49.1565, TrackingManager.currentLocation.value!!.latitude, 0.0001)
        assertEquals(16.3510, TrackingManager.currentLocation.value!!.longitude, 0.0001)
    }

    @Test
    fun parseGpxContent_supportsMapyCzRteptAndMultilineTrkpt() {
        val mapyCzGpx = """
            <?xml version="1.0" encoding="UTF-8"?>
            <gpx version="1.1" creator="Mapy.cz">
              <rte>
                <rtept lon="16.3510" lat="49.1565">
                  <ele>348.5</ele>
                </rtept>
                <rtept lat="49.1580" lon="16.3490"/>
              </rte>
            </gpx>
        """.trimIndent()

        val points = GpxExporter.parseGpxContent(mapyCzGpx)
        assertEquals(2, points.size)
        assertEquals(49.1565, points[0].latitude, 0.0001)
        assertEquals(16.3510, points[0].longitude, 0.0001)
        assertEquals(348.5, points[0].altitudeMeters!!, 0.1)
        assertEquals(49.1580, points[1].latitude, 0.0001)
    }

    @Test
    fun addPoint_midpointOnLongStraightSegment_usesCrossTrackDistanceAndStaysOnRoute() {
        // Two GPX route vertices ~445 meters apart north-to-south (49.1200 -> 49.1240).
        // Point-to-vertex distance at the midpoint (49.1220) would be ~222 m and falsely trigger "Off route (>60 m)".
        // With perpendicular Point-to-Segment (Cross-Track) projection, deviation is 0 m.
        val route = listOf(
            TrackPoint(49.1200, 16.3350),
            TrackPoint(49.1240, 16.3350)
        )
        TrackingManager.setPlannedRoute("Straight forest segment", route)

        val midpoint = TrackPoint(49.1220, 16.3350, accuracyMeters = 4.0f)
        val crossTrackDist = TrackingManager.calculateMinDistanceToRouteMeters(
            midpoint.latitude,
            midpoint.longitude,
            route
        )
        assertEquals(0.0, crossTrackDist, 0.5)

        TrackingManager.addPoint(midpoint)
        assertFalse(TrackingManager.isOffRoute.value)
    }

    @Test
    fun setPlannedRoute_cancelAndReload_clearsOffRouteAndRestoresNavigation() {
        val route = listOf(
            TrackPoint(49.1246, 16.3353),
            TrackPoint(49.1268, 16.3321)
        )
        TrackingManager.setPlannedRoute("Sample_Route", route)
        assertEquals("Sample_Route", TrackingManager.plannedRouteName.value)
        assertEquals(2, TrackingManager.plannedRoutePoints.value.size)

        // Step off-route (> 60 m)
        TrackingManager.addPoint(TrackPoint(49.1350, 16.3500, accuracyMeters = 4.0f))
        assertTrue(TrackingManager.isOffRoute.value)

        // Clear active route -> resets planned route and off-route alert
        TrackingManager.setPlannedRoute(null, emptyList())
        assertNull(TrackingManager.plannedRouteName.value)
        assertTrue(TrackingManager.plannedRoutePoints.value.isEmpty())
        assertFalse(TrackingManager.isOffRoute.value)

        // Reload the same route -> immediately restores all points
        TrackingManager.setPlannedRoute("Sample_Route", route.toList())
        assertEquals("Sample_Route", TrackingManager.plannedRouteName.value)
        assertEquals(2, TrackingManager.plannedRoutePoints.value.size)
    }

    @Test
    fun deleteGpxFile_deletesFileAndRecordsInDeletedRegistry() {
        val tempDir = kotlin.io.path.createTempDirectory("gpx_test").toFile()
        try {
            val gpxFile = java.io.File(tempDir, "Test_Route.gpx")
            gpxFile.writeText("<gpx></gpx>")
            assertTrue(gpxFile.exists())

            val deleted = GpxExporter.deleteGpxFile(gpxFile)
            assertTrue(deleted)
            assertFalse(gpxFile.exists())

            // Verify that the file name is recorded in .deleted_tracks so external folder sync never restores it
            val registry = java.io.File(tempDir, ".deleted_tracks")
            assertTrue(registry.exists())
            assertTrue(registry.readLines().contains("Test_Route.gpx"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun addPoint_duringActiveTrekInForest_updatesLocationAndTrackSmoothly() {
        val now = 1_700_000_000_000L
        TrackingManager.setTrackingActive(true)

        // 1. Open clearing (accuracy 5.0 m)
        val clearingPoint = TrackPoint(
            latitude = 49.1246,
            longitude = 16.3353,
            timestampMillis = now,
            accuracyMeters = 5.0f
        )
        TrackingManager.addPoint(clearingPoint)
        assertEquals(1, TrackingManager.trackPoints.value.size)

        // 2. 12 seconds later, enter dense forest canyon (satellite accuracy 14.5 m)
        val forestPoint = TrackPoint(
            latitude = 49.1252,
            longitude = 16.3345,
            timestampMillis = now + 12_000L,
            accuracyMeters = 14.5f
        )
        TrackingManager.addPoint(forestPoint)

        // Live map position and recorded GPX track advance smoothly (no 3-minute freeze)
        assertEquals(49.1252, TrackingManager.currentLocation.value!!.latitude, 0.0001)
        assertEquals(2, TrackingManager.trackPoints.value.size)

        // 3. Coarse cell-tower estimate (accuracy 85 m) is still rejected
        val btsJump = TrackPoint(
            latitude = 49.1500,
            longitude = 16.3600,
            timestampMillis = now + 20_000L,
            accuracyMeters = 85.0f
        )
        TrackingManager.addPoint(btsJump)
        assertEquals(49.1252, TrackingManager.currentLocation.value!!.latitude, 0.0001)
        assertEquals(2, TrackingManager.trackPoints.value.size)
    }

    @Test
    fun wgs84ToMslAltitude_subtractsCzechGeoidUndulationAccurately() {
        // Zbýšov / Oslavany (49.160659, 16.344159):
        // Android GPS returns WGS84 ellipsoidal height = 412.2 m.
        // True MSL terrain elevation is ~368 m (EGM2008 geoid undulation is +44.56 m).
        val mslZbysov = BarometricAltimeterManager.wgs84ToMslAltitude(
            wgs84AltitudeMeters = 412.2,
            latitude = 49.160659,
            longitude = 16.344159
        )
        assertEquals(367.64, mslZbysov, 0.5)

        // Prague (50.08, 14.43): EGM2008 geoid undulation is ~46.5 m
        val geoidPrague = BarometricAltimeterManager.estimateEgm2008GeoidUndulationMeters(50.08, 14.43)
        assertEquals(46.5, geoidPrague, 0.4)
    }

    @Test
    fun addPoint_outOfOrderTimestamp_ignoresStaleLocationFix() {
        val now = 1_700_000_000_000L
        TrackingManager.setTrackingActive(true)

        val current = TrackPoint(49.1246, 16.3353, timestampMillis = now + 10_000L, accuracyMeters = 4.0f)
        TrackingManager.addPoint(current)
        assertEquals(1, TrackingManager.trackPoints.value.size)

        // Older location arriving late must be discarded
        val stale = TrackPoint(49.1260, 16.3370, timestampMillis = now + 5_000L, accuracyMeters = 4.0f)
        TrackingManager.addPoint(stale)

        assertEquals(1, TrackingManager.trackPoints.value.size)
        assertEquals(49.1246, TrackingManager.currentLocation.value!!.latitude, 0.0001)
    }

    @Test
    fun addPoint_unrealisticVelocitySpike_rejectsMultipathJump() {
        val now = 1_700_000_000_000L
        TrackingManager.setTrackingActive(true)

        TrackingManager.addPoint(TrackPoint(49.1246, 16.3353, timestampMillis = now, accuracyMeters = 5.0f))
        assertEquals(1, TrackingManager.trackPoints.value.size)

        // ~1.5 km jump in 2 seconds (~750 m/s >> 35 m/s limit) must be rejected
        TrackingManager.addPoint(TrackPoint(49.1380, 16.3353, timestampMillis = now + 2_000L, accuracyMeters = 8.0f))
        assertEquals(1, TrackingManager.trackPoints.value.size)
        assertEquals(0.0, TrackingManager.totalDistanceMeters.value, 0.001)
    }

    @Test
    fun buildGpxXml_escapesSpecialXmlCharactersInTrackName() {
        val xml = GpxExporter.buildGpxXml(
            trackName = "Brno & Pálava <Ridge>",
            points = listOf(TrackPoint(48.87, 16.65, altitudeMeters = 550.0, timestampMillis = 1_700_000_000_000L))
        )
        assertTrue(xml.contains("<name>Brno &amp; Pálava &lt;Ridge&gt;</name>"))
    }

    @Test
    fun calculateBearingDegrees_returnsExactCardinalDirections() {
        val north = TrackingManager.calculateBearingDegrees(49.0, 16.0, 50.0, 16.0)
        val east = TrackingManager.calculateBearingDegrees(49.0, 16.0, 49.0, 17.0)
        val south = TrackingManager.calculateBearingDegrees(50.0, 16.0, 49.0, 16.0)
        val west = TrackingManager.calculateBearingDegrees(49.0, 17.0, 49.0, 16.0)

        assertTrue(north < 1f || north > 359f)
        assertEquals(90.0f, east, 1.5f)
        assertEquals(180.0f, south, 1.0f)
        assertEquals(270.0f, west, 1.5f)
    }

    @Test
    fun calculateRemainingRouteStats_computesDistanceAndPositiveAscentFromClosestPoint() {
        TrackingManager.setPlannedRoute(null, emptyList())
        assertNull(TrackingManager.calculateRemainingRouteStats(49.0, 16.0))

        val p0 = TrackPoint(49.000, 16.000, altitudeMeters = 300.0)
        val p1 = TrackPoint(49.010, 16.000, altitudeMeters = 450.0) // +150 m
        val p2 = TrackPoint(49.020, 16.000, altitudeMeters = 400.0) // descent (-50 m ignored)
        val p3 = TrackPoint(49.030, 16.000, altitudeMeters = 520.0) // +120 m
        TrackingManager.setPlannedRoute("RidgeLoop", listOf(p0, p1, p2, p3))

        // Standing near p1: only p1 -> p2 -> p3 remains, positive climb = +120 m
        val stats = TrackingManager.calculateRemainingRouteStats(49.0102, 16.0001)
        assertNotNull(stats)
        val expectedKm = (
            TrackingManager.calculateDistanceMeters(p1.latitude, p1.longitude, p2.latitude, p2.longitude) +
                TrackingManager.calculateDistanceMeters(p2.latitude, p2.longitude, p3.latitude, p3.longitude)
            ) / 1000.0
        assertEquals(expectedKm, stats!!.first, 0.01)
        assertEquals(120, stats.second)
    }

    @Test
    fun summarizePoints_computesDistancePositiveAscentAndShortTrackEdgeCases() {
        val emptySummary = GpxExporter.summarizePoints(emptyList())
        assertEquals(0, emptySummary.pointCount)
        assertEquals(0.0, emptySummary.distanceKm, 0.001)
        assertEquals(0, emptySummary.ascentMeters)

        val singleSummary = GpxExporter.summarizePoints(listOf(TrackPoint(49.0, 16.0, altitudeMeters = 300.0)))
        assertEquals(1, singleSummary.pointCount)
        assertEquals(0.0, singleSummary.distanceKm, 0.001)
        assertEquals(0, singleSummary.ascentMeters)

        val p0 = TrackPoint(49.000, 16.000, altitudeMeters = 250.0)
        val p1 = TrackPoint(49.010, 16.000, altitudeMeters = 375.0) // +125 m
        val p2 = TrackPoint(49.020, 16.000, altitudeMeters = 310.0) // descent ignored
        val p3 = TrackPoint(49.030, 16.000, altitudeMeters = 390.0) // +80 m -> total +205 m
        val summary = GpxExporter.summarizePoints(listOf(p0, p1, p2, p3))

        val expectedKm = (
            TrackingManager.calculateDistanceMeters(p0.latitude, p0.longitude, p1.latitude, p1.longitude) +
                TrackingManager.calculateDistanceMeters(p1.latitude, p1.longitude, p2.latitude, p2.longitude) +
                TrackingManager.calculateDistanceMeters(p2.latitude, p2.longitude, p3.latitude, p3.longitude)
            ) / 1000.0

        assertEquals(4, summary.pointCount)
        assertEquals(expectedKm, summary.distanceKm, 0.01)
        assertEquals(205, summary.ascentMeters)
    }

    @Test
    fun shouldPersistCalibration_throttlesFrequentTinyShiftsUntilIntervalOrTwoMeters() {
        val t0 = 1_700_000_000_000L
        // Initial persistence must always happen
        assertTrue(BarometricAltimeterManager.shouldPersistCalibration(Double.NaN, 12.5, 0L, t0))
        // 0.4 m shift after only 5 seconds must be skipped
        assertFalse(BarometricAltimeterManager.shouldPersistCalibration(12.5, 12.9, t0, t0 + 5_000L))
        // >= 2.0 m offset shift must persist immediately
        assertTrue(BarometricAltimeterManager.shouldPersistCalibration(12.5, 14.6, t0, t0 + 5_000L))
        // >= 60 s elapsed must persist even for tiny shifts
        assertTrue(BarometricAltimeterManager.shouldPersistCalibration(12.5, 12.6, t0, t0 + 60_000L))
        // Forced flush (stop()) must always persist
        assertTrue(BarometricAltimeterManager.shouldPersistCalibration(12.5, 12.5, t0, t0 + 1_000L, force = true))
    }

    @Test
    fun formatCompassCardinal_mapsAllEightWindsAndWraparoundAccurately() {
        assertEquals("N", cz.offgrid.maps.presentation.ui.formatCompassCardinal(0f))
        assertEquals("N", cz.offgrid.maps.presentation.ui.formatCompassCardinal(359.9f))
        assertEquals("NE", cz.offgrid.maps.presentation.ui.formatCompassCardinal(45f))
        assertEquals("E", cz.offgrid.maps.presentation.ui.formatCompassCardinal(90f))
        assertEquals("SE", cz.offgrid.maps.presentation.ui.formatCompassCardinal(135f))
        assertEquals("S", cz.offgrid.maps.presentation.ui.formatCompassCardinal(180f))
        assertEquals("SW", cz.offgrid.maps.presentation.ui.formatCompassCardinal(225f))
        assertEquals("W", cz.offgrid.maps.presentation.ui.formatCompassCardinal(270f))
        assertEquals("NW", cz.offgrid.maps.presentation.ui.formatCompassCardinal(315f))
    }

    @Test
    fun downsampleTrackForDisplay_preservesEndpointsAndCapsLargeHikes() {
        val shortTrack = List(50) { i -> TrackPoint(49.0 + i * 0.0001, 16.0) }
        assertEquals(50, cz.offgrid.maps.presentation.ui.map.downsampleTrackForDisplay(shortTrack, maxPoints = 600).size)

        val longTrack = List(10_000) { i -> TrackPoint(49.0 + i * 0.00001, 16.0 + i * 0.00001) }
        val decimated = cz.offgrid.maps.presentation.ui.map.downsampleTrackForDisplay(longTrack, maxPoints = 600)
        assertEquals(600, decimated.size)
        assertEquals("Start point must always be preserved", longTrack.first(), decimated.first())
        assertEquals("Latest GPS point must always be preserved", longTrack.last(), decimated.last())
    }

    @Test
    fun quantizeCoordBucket_groupsJitterWithin50MetersAndAdvancesOnMovement() {
        val a = cz.offgrid.maps.presentation.ui.quantizeCoordBucket(49.12460, 16.33530)
        val jitter = cz.offgrid.maps.presentation.ui.quantizeCoordBucket(49.12465, 16.33535)
        val moved100m = cz.offgrid.maps.presentation.ui.quantizeCoordBucket(49.12560, 16.33530)

        assertEquals("Tiny ~7 m GPS jitter must stay in the same quantization bucket", a, jitter)
        assertTrue("Moving ~110 m must advance to a new bucket", a != moved100m)
    }

    @Test
    fun addPoint_rejectsStationaryMultipathDegradationWithin20Seconds() {
        val t0 = 1_700_000_000_000L
        TrackingManager.addPoint(
            TrackPoint(49.1900, 16.6100, timestampMillis = t0, accuracyMeters = 4.0f, speedMps = 0.0f)
        )
        // 15 s later (past the 8 s guard), a 16 m stationary multipath spike arrives -> must be rejected
        TrackingManager.addPoint(
            TrackPoint(49.1902, 16.6102, timestampMillis = t0 + 15_000L, accuracyMeters = 16.0f, speedMps = 0.2f)
        )
        assertEquals(49.1900, TrackingManager.currentLocation.value!!.latitude, 0.00001)
    }

    @Test
    fun addPoint_dampensStationaryIndoorCoarseJitterAndSnapsOnSharpOutdoorLock() {
        val t0 = 1_700_000_000_000L
        // Two coarse indoor fixes (~11 m apart, both 18 m uncertainty) -> blended smoothly instead of full jump
        TrackingManager.addPoint(
            TrackPoint(49.19000, 16.61000, timestampMillis = t0, accuracyMeters = 18.0f, speedMps = 0.0f)
        )
        TrackingManager.addPoint(
            TrackPoint(49.19010, 16.61000, timestampMillis = t0 + 2_000L, accuracyMeters = 18.0f, speedMps = 0.0f)
        )
        val dampedLat = TrackingManager.currentLocation.value!!.latitude
        assertEquals("Equal-variance stationary coarse fixes should average smoothly", 49.19005, dampedLat, 0.00001)

        // Stepping outside: crisp 4 m satellite lock snaps immediately with zero lag
        TrackingManager.addPoint(
            TrackPoint(49.19012, 16.61000, timestampMillis = t0 + 4_000L, accuracyMeters = 4.0f, speedMps = 1.2f)
        )
        assertEquals(49.19012, TrackingManager.currentLocation.value!!.latitude, 0.000001)
    }

    @Test
    fun chunkedTrackList_preservesImmutableSnapshotsAcrossMultiChunkBoundaries() {
        var list = ChunkedTrackList.EMPTY
        val snapshots = mutableListOf<List<TrackPoint>>()
        for (i in 0 until 205) {
            list = list.append(TrackPoint(46.0 + i * 0.0001, 7.7 + i * 0.0001, timestampMillis = i.toLong()))
            if (i == 0 || i == 63 || i == 64 || i == 128 || i == 204) {
                snapshots.add(list)
            }
        }
        assertEquals(listOf(1, 64, 65, 129, 205), snapshots.map { it.size })
        // Earlier snapshots must remain 100% immutable after subsequent appends
        assertEquals(64, snapshots[1].size)
        assertEquals(63L, snapshots[1].last().timestampMillis)
        for (i in 0 until 205) {
            assertEquals(i.toLong(), list[i].timestampMillis)
        }
        assertEquals(list.toList(), list)
        assertFalse(list.equals(snapshots[1]))
    }

    @Test
    fun calculateRemainingRouteStats_handlesLoopRouteStartMidpointFinishWithoutSnappingToZeroAtStart() {
        // Closed loop hike starting and ending at the exact same trailhead (49.000, 16.000):
        // North 2.2 km -> East 2.2 km -> South 2.2 km -> West 2.2 km back to (49.000, 16.000)
        val loop = buildList {
            for (step in 0..20) add(TrackPoint(49.000 + step * 0.001, 16.000, altitudeMeters = 300.0 + step * 5.0))
            for (step in 1..20) add(TrackPoint(49.020, 16.000 + step * 0.0015, altitudeMeters = 400.0 + step * 5.0))
            for (step in 1..20) add(TrackPoint(49.020 - step * 0.001, 16.030, altitudeMeters = 500.0 - step * 5.0))
            for (step in 1..20) add(TrackPoint(49.000, 16.030 - step * 0.0015, altitudeMeters = 400.0 - step * 5.0))
        }
        assertEquals(loop.first().latitude, loop.last().latitude, 1e-7)
        assertEquals(loop.first().longitude, loop.last().longitude, 1e-7)

        TrackingManager.setPlannedRoute("ClosedLoop", loop)

        // 1. Standing right at the shared start/finish parking lot -> must report full ~8.8 km loop, NOT 0.0 km!
        val atStart = TrackingManager.calculateRemainingRouteStats(49.00001, 16.00001)!!
        assertTrue("Loop start must report full route (> 8 km), got ${atStart.first}", atStart.first > 8.0)
        assertEquals(200, atStart.second)

        // 2. Halfway around the loop at NE corner (49.020, 16.030) -> ~4.4 km and 0 m ascent remaining
        val atHalfway = TrackingManager.calculateRemainingRouteStats(49.020, 16.030)!!
        assertTrue("Halfway around loop should have ~4..5 km left, got ${atHalfway.first}", atHalfway.first in 3.8..5.0)
        assertEquals(0, atHalfway.second)

        // 3. Approaching finish on final western leg and arriving back at (49.000, 16.000) -> now snaps cleanly to 0.0 km!
        TrackingManager.calculateRemainingRouteStats(49.000, 16.003)
        val atFinish = TrackingManager.calculateRemainingRouteStats(49.00001, 16.00001)!!
        assertEquals(0.0, atFinish.first, 0.05)
    }

    @Test
    fun calculateDistanceMeters_isFiniteForAntipodalPoints_andCameraFocusLifecycleWorks() {
        val antipodal = TrackingManager.calculateDistanceMeters(-90.0, 0.0, 90.0, 180.0)
        assertTrue("Antipodal Haversine distance must be finite (~20,015 km), got $antipodal", antipodal.isFinite() && antipodal > 20_000_000.0)

        val focusPt = TrackPoint(46.0207, 7.7491)
        TrackingManager.requestCameraFocus(focusPt)
        assertEquals(focusPt, TrackingManager.pendingCameraFocus.value)
        TrackingManager.consumePendingCameraFocus()
        assertNull(TrackingManager.pendingCameraFocus.value)
    }

    @Test
    fun calculateMinDistanceToRouteMeters_matchesExactSegmentMinimumAndHandlesDegenerateSegment() {
        val route = listOf(
            TrackPoint(49.000, 16.000),
            TrackPoint(49.000, 16.000), // degenerate zero-length segment
            TrackPoint(49.005, 16.000),
            TrackPoint(49.005, 16.010)
        )
        // Exact vertex -> 0.0 m
        assertEquals(0.0, TrackingManager.calculateMinDistanceToRouteMeters(49.005, 16.000, route), 1e-6)
        // Off-route point near second segment -> must match exact per-segment minimum
        val pLat = 49.0025
        val pLon = 16.0012
        val expected = (0 until route.size - 1).minOf { i ->
            TrackingManager.calculateDistanceToSegmentMeters(
                pLat, pLon, route[i].latitude, route[i].longitude, route[i + 1].latitude, route[i + 1].longitude
            )
        }
        assertEquals(expected, TrackingManager.calculateMinDistanceToRouteMeters(pLat, pLon, route), 1e-6)
    }
}
