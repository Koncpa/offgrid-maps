package cz.offgrid.maps.presentation.ui

import cz.offgrid.maps.data.map.OfflinePresetRegion
import cz.offgrid.maps.domain.model.TrackPoint
import cz.offgrid.maps.presentation.ui.map.downsampleTrackForDisplay
import cz.offgrid.maps.presentation.ui.map.isSameRoutePoints
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for pure navigation, offline-prompt gating, compass formatting,
 * and route-render deduplication helpers backing MapScreen and MapLibreMapView.
 */
class MapScreenLogicTest {

    @Test
    fun overlayPage_parentPage_walksEntireHierarchyAndStopsAtRoots() {
        val country = OverlayPage.MapsCountry(continentName = "Europe", countryName = "Switzerland")
        val continent = country.parentPage()
        assertEquals(OverlayPage.MapsContinent("Europe"), continent)
        assertEquals(OverlayPage.MapsRoot, continent?.parentPage())
        assertNull(OverlayPage.MapsRoot.parentPage())

        assertEquals(OverlayPage.MapsRoot, OverlayPage.MapsSaved.parentPage())
        assertNull(OverlayPage.Routes.parentPage())
        assertNull(OverlayPage.Pois.parentPage())
    }

    @Test
    fun overlayPage_tabIndex_matchesRoutesMapsAndPois() {
        assertEquals(0, OverlayPage.Routes.tabIndex)
        assertEquals(2, OverlayPage.Pois.tabIndex)
        assertEquals(1, OverlayPage.MapsRoot.tabIndex)
        assertEquals(1, OverlayPage.MapsSaved.tabIndex)
        assertEquals(1, OverlayPage.MapsContinent("North America").tabIndex)
        assertEquals(1, OverlayPage.MapsCountry("North America", "USA").tabIndex)
    }

    @Test
    fun shouldShowOfflinePrompt_blocksUntilReadyOrWhenDismissedOrDownloading() {
        fun check(
            hasSavedSummary: Boolean = false,
            isSavedRegionsLoaded: Boolean = true,
            isGlobalCatalogLoaded: Boolean = true,
            isOfflineReady: Boolean = false,
            hasSavedRegions: Boolean = false,
            isDownloading: Boolean = false,
            offlineStatus: String = "NO MAP",
            isDismissed: Boolean = false,
            hasGpsFix: Boolean = true
        ) = shouldShowOfflinePrompt(
            hasSavedSummary = hasSavedSummary,
            isSavedRegionsLoaded = isSavedRegionsLoaded,
            isGlobalCatalogLoaded = isGlobalCatalogLoaded,
            isOfflineReady = isOfflineReady,
            hasSavedRegions = hasSavedRegions,
            isDownloading = isDownloading,
            offlineStatus = offlineStatus,
            isDismissed = isDismissed,
            hasGpsFix = hasGpsFix
        )

        assertTrue("Expected prompt when all preconditions are met", check())
        assertFalse(check(hasSavedSummary = true))
        assertFalse(check(isSavedRegionsLoaded = false))
        assertFalse(check(isGlobalCatalogLoaded = false))
        assertFalse(check(isOfflineReady = true))
        assertFalse(check(hasSavedRegions = true))
        assertFalse(check(isDownloading = true))
        assertFalse(check(offlineStatus = "OFFLINE"))
        assertFalse(check(offlineStatus = "DL 42%"))
        assertFalse(check(isDismissed = true))
        assertFalse(check(hasGpsFix = false))
    }

    @Test
    fun findNearestOfflinePromptRegion_returnsClosestWithin250KmAndNullBeyondLimit() {
        val catalog = listOf(
            OfflinePresetRegion("ch_valais", "Valais", "Zermatt", 46.0207, 7.7491),
            OfflinePresetRegion("at_tyrol", "Tyrol", "Innsbruck", 47.2692, 11.4041),
            OfflinePresetRegion("us_yosemite", "Yosemite", "CA", 37.7459, -119.5332)
        )

        // Near Zermatt -> picks Valais
        val nearZermatt = findNearestOfflinePromptRegion(catalog, 46.05, 7.80)
        assertEquals("ch_valais", nearZermatt?.id)

        // Near Innsbruck -> picks Tyrol
        val nearInnsbruck = findNearestOfflinePromptRegion(catalog, 47.30, 11.35)
        assertEquals("at_tyrol", nearInnsbruck?.id)

        // Tokyo is far beyond 250 km from every listed region -> must return null
        assertNull(findNearestOfflinePromptRegion(catalog, 35.6762, 139.6503))

        // Empty catalog -> must return null
        assertNull(findNearestOfflinePromptRegion(emptyList(), 46.02, 7.74))
    }

    @Test
    fun formatCompassCardinal_mapsAllEightWindsAndWrapAroundEdges() {
        assertEquals("N", formatCompassCardinal(0f))
        assertEquals("N", formatCompassCardinal(22.4f))
        assertEquals("NE", formatCompassCardinal(22.5f))
        assertEquals("NE", formatCompassCardinal(45f))
        assertEquals("E", formatCompassCardinal(90f))
        assertEquals("SE", formatCompassCardinal(135f))
        assertEquals("S", formatCompassCardinal(180f))
        assertEquals("SW", formatCompassCardinal(225f))
        assertEquals("W", formatCompassCardinal(270f))
        assertEquals("NW", formatCompassCardinal(315f))
        assertEquals("NW", formatCompassCardinal(337.4f))
        assertEquals("N", formatCompassCardinal(337.5f))
        assertEquals("N", formatCompassCardinal(359.9f))
        assertEquals("N", formatCompassCardinal(360f))
    }

    @Test
    fun isSameRoutePoints_skipsUnchangedOrEmptyAndDetectsFirstRenderOrNewList() {
        val route = listOf(TrackPoint(46.02, 7.74), TrackPoint(46.03, 7.75))
        val cloned = route.toList().map { it.copy() }

        // First render (rendered == null) must never be skipped
        assertFalse(isSameRoutePoints(null, emptyList()))
        assertFalse(isSameRoutePoints(null, route))

        // Same instance on wrist raise -> skip
        assertTrue(isSameRoutePoints(route, route))

        // Two distinct empty lists -> skip
        assertTrue(isSameRoutePoints(emptyList(), mutableListOf()))

        // New non-empty list instance (even with updated route) or empty -> non-empty -> render
        assertFalse(isSameRoutePoints(route, cloned))
        assertFalse(isSameRoutePoints(emptyList(), route))
        assertFalse(isSameRoutePoints(route, emptyList()))
    }

    @Test
    fun downsampleTrackForDisplay_preservesEndpointsAndBoundsLength() {
        val shortTrack = List(50) { i -> TrackPoint(46.0 + i * 0.001, 7.7 + i * 0.001) }
        assertSame(shortTrack, downsampleTrackForDisplay(shortTrack, maxPoints = 600))
        assertSame(shortTrack, downsampleTrackForDisplay(shortTrack, maxPoints = 1))

        val longTrack = List(2500) { i -> TrackPoint(46.0 + i * 0.0001, 7.7 + i * 0.0001) }
        val sampled = downsampleTrackForDisplay(longTrack, maxPoints = 100)
        assertEquals(100, sampled.size)
        assertEquals(longTrack.first(), sampled.first())
        assertEquals(longTrack.last(), sampled.last())
    }

    @Test
    fun formatCompassCardinal_normalizesNegativeWrappedAndNonFiniteAzimuthsAccurately() {
        assertEquals("NW", formatCompassCardinal(-25f)) // 335° -> NW (must not truncate toward 0 = N)
        assertEquals("NW", formatCompassCardinal(-45f)) // 315° -> NW
        assertEquals("W", formatCompassCardinal(-90f))  // 270° -> W
        assertEquals("S", formatCompassCardinal(-180f)) // 180° -> S
        assertEquals("NE", formatCompassCardinal(405f)) // 45°  -> NE
        assertEquals("N", formatCompassCardinal(Float.NaN))
        assertEquals("N", formatCompassCardinal(Float.POSITIVE_INFINITY))
    }

    @Test
    fun downsampleTrackForDisplay_respectsPlannedRouteDisplayCap() {
        val cap = cz.offgrid.maps.presentation.ui.map.MAX_RENDERED_PLANNED_ROUTE_POINTS
        val normalRoute = List(1500) { i -> TrackPoint(46.0 + i * 0.0001, 7.7) }
        assertSame(normalRoute, downsampleTrackForDisplay(normalRoute, maxPoints = cap))

        val hugeRoute = List(10_000) { i -> TrackPoint(46.0 + i * 0.00005, 7.7 + i * 0.00005) }
        val decimated = downsampleTrackForDisplay(hugeRoute, maxPoints = cap)
        assertEquals(cap, decimated.size)
        assertEquals(hugeRoute.first(), decimated.first())
        assertEquals(hugeRoute.last(), decimated.last())
    }
}
