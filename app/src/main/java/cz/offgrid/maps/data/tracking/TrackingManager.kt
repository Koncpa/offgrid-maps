package cz.offgrid.maps.data.tracking

import cz.offgrid.maps.domain.model.TrackPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.*

/**
 * Persistent-style immutable random-access list backed by fixed 64-element chunks so appending
 * a new GPS fix copies at most 64 references (`O(1)`) instead of copying the entire multi-hour track (`O(N)`).
 */
internal class ChunkedTrackList private constructor(
    private val fullChunks: Array<Array<TrackPoint>>,
    private val tail: Array<TrackPoint>
) : AbstractList<TrackPoint>(), RandomAccess {

    override val size: Int = fullChunks.size * CHUNK_SIZE + tail.size

    override fun get(index: Int): TrackPoint {
        if (index < 0 || index >= size) {
            throw IndexOutOfBoundsException("index=$index, size=$size")
        }
        val chunkIdx = index ushr CHUNK_SHIFT
        val offset = index and CHUNK_MASK
        return if (chunkIdx < fullChunks.size) fullChunks[chunkIdx][offset] else tail[offset]
    }

    fun append(point: TrackPoint): ChunkedTrackList {
        val nextTailSize = tail.size + 1
        return if (nextTailSize == CHUNK_SIZE) {
            val sealedChunk = Array(CHUNK_SIZE) { i -> if (i < tail.size) tail[i] else point }
            val nextFull = Array(fullChunks.size + 1) { i ->
                if (i < fullChunks.size) fullChunks[i] else sealedChunk
            }
            ChunkedTrackList(nextFull, EMPTY_CHUNK)
        } else {
            val nextTail = Array(nextTailSize) { i -> if (i < tail.size) tail[i] else point }
            ChunkedTrackList(fullChunks, nextTail)
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is List<*>) return false
        if (size != other.size) return false
        return super.equals(other)
    }

    override fun hashCode(): Int = super.hashCode()

    companion object {
        private const val CHUNK_SHIFT = 6
        internal const val CHUNK_SIZE = 1 shl CHUNK_SHIFT // 64
        private const val CHUNK_MASK = CHUNK_SIZE - 1
        private val EMPTY_CHUNK: Array<TrackPoint> = emptyArray()
        private val EMPTY_FULL: Array<Array<TrackPoint>> = emptyArray()

        val EMPTY = ChunkedTrackList(EMPTY_FULL, EMPTY_CHUNK)

        fun singleton(point: TrackPoint): ChunkedTrackList =
            ChunkedTrackList(EMPTY_FULL, arrayOf(point))
    }
}

/**
 * Central state manager for track recording, barometric elevation gain, and GPX route navigation.
 */
object TrackingManager {

    private val _isTracking = MutableStateFlow(false)
    val isTracking: StateFlow<Boolean> = _isTracking.asStateFlow()

    private val _recordingStartMillis = MutableStateFlow(0L)
    val recordingStartMillis: StateFlow<Long> = _recordingStartMillis.asStateFlow()

    private var chunkedTrackPoints: ChunkedTrackList = ChunkedTrackList.EMPTY
    private val _trackPoints = MutableStateFlow<List<TrackPoint>>(ChunkedTrackList.EMPTY)
    val trackPoints: StateFlow<List<TrackPoint>> = _trackPoints.asStateFlow()

    private val _totalDistanceMeters = MutableStateFlow(0.0)
    val totalDistanceMeters: StateFlow<Double> = _totalDistanceMeters.asStateFlow()

    private val _currentAltitudeMeters = MutableStateFlow<Double?>(null)
    val currentAltitudeMeters: StateFlow<Double?> = _currentAltitudeMeters.asStateFlow()

    private val _totalAscentMeters = MutableStateFlow(0.0)
    val totalAscentMeters: StateFlow<Double> = _totalAscentMeters.asStateFlow()

    private var referenceAltitudeForAscent: Double? = null

    private val _currentLocation = MutableStateFlow<TrackPoint?>(null)
    val currentLocation: StateFlow<TrackPoint?> = _currentLocation.asStateFlow()

    private val _lastSavedSummary = MutableStateFlow<String?>(null)
    val lastSavedSummary: StateFlow<String?> = _lastSavedSummary.asStateFlow()

    // Active planned GPX route for on-map navigation
    private val _plannedRoutePoints = MutableStateFlow<List<TrackPoint>>(emptyList())
    val plannedRoutePoints: StateFlow<List<TrackPoint>> = _plannedRoutePoints.asStateFlow()

    private val _plannedRouteName = MutableStateFlow<String?>(null)
    val plannedRouteName: StateFlow<String?> = _plannedRouteName.asStateFlow()

    private val _isOffRoute = MutableStateFlow(false)
    val isOffRoute: StateFlow<Boolean> = _isOffRoute.asStateFlow()

    private val _pendingCameraFocus = MutableStateFlow<TrackPoint?>(null)
    val pendingCameraFocus: StateFlow<TrackPoint?> = _pendingCameraFocus.asStateFlow()

    fun requestCameraFocus(point: TrackPoint?) {
        _pendingCameraFocus.value = point
    }

    fun consumePendingCameraFocus() {
        _pendingCameraFocus.value = null
    }

    fun setTrackingActive(active: Boolean) {
        if (active && !_isTracking.value) {
            chunkedTrackPoints = ChunkedTrackList.EMPTY
            _trackPoints.value = chunkedTrackPoints
            _totalDistanceMeters.value = 0.0
            _totalAscentMeters.value = 0.0
            referenceAltitudeForAscent = _currentAltitudeMeters.value
            _recordingStartMillis.value = System.currentTimeMillis()
            _lastSavedSummary.value = null
            _isTracking.value = true

            _currentLocation.value?.let { startPt ->
                val alt = _currentAltitudeMeters.value ?: startPt.altitudeMeters
                chunkedTrackPoints = ChunkedTrackList.singleton(
                    startPt.copy(
                        altitudeMeters = alt,
                        timestampMillis = System.currentTimeMillis()
                    )
                )
                _trackPoints.value = chunkedTrackPoints
            }
        } else if (!active) {
            _isTracking.value = false
            // Clear the live recorded polyline and session counters after GPX export
            // so the finished orange trace disappears from the map until a new route is loaded.
            chunkedTrackPoints = ChunkedTrackList.EMPTY
            _trackPoints.value = chunkedTrackPoints
            _totalDistanceMeters.value = 0.0
            _totalAscentMeters.value = 0.0
            referenceAltitudeForAscent = _currentAltitudeMeters.value
            _recordingStartMillis.value = 0L
        }
    }

    fun setSavedSummary(summary: String?) {
        _lastSavedSummary.value = summary
    }

    /**
     * Applies a GPS-derived altimeter calibration offset without counting the calibration
     * step toward [totalAscentMeters]. When [shiftMeters] is non-null and a reference baseline
     * already exists, the baseline shifts by [shiftMeters] so any real in-progress climb is preserved.
     */
    fun applyAltitudeCalibration(altitudeMeters: Double, shiftMeters: Double? = null) {
        _currentAltitudeMeters.value = altitudeMeters
        val ref = referenceAltitudeForAscent
        referenceAltitudeForAscent = if (shiftMeters != null && ref != null) {
            ref + shiftMeters
        } else {
            altitudeMeters
        }
    }

    /**
     * Updates current elevation (from barometer or GPS fallback) and accumulates
     * elevation gain with hysteresis during active recording.
     */
    fun updateAltitude(altitudeMeters: Double, isBarometric: Boolean) {
        _currentAltitudeMeters.value = altitudeMeters

        if (!_isTracking.value) {
            referenceAltitudeForAscent = altitudeMeters
            return
        }

        val ref = referenceAltitudeForAscent
        if (ref == null) {
            referenceAltitudeForAscent = altitudeMeters
            return
        }

        // Hysteresis threshold: 3 m for accurate barometer, 7 m for GPS fallback (filters sensor noise)
        val threshold = if (isBarometric) 3.0 else 7.0
        val diff = altitudeMeters - ref
        if (diff >= threshold) {
            _totalAscentMeters.value += diff
            referenceAltitudeForAscent = altitudeMeters
        } else if (diff <= -threshold) {
            // Shift reference altitude down on descent to measure subsequent climbs accurately
            referenceAltitudeForAscent = altitudeMeters
        }
    }

    @Volatile
    private var plannedSuffixDistanceMeters: DoubleArray = DoubleArray(0)
    @Volatile
    private var plannedSuffixAscentMeters: DoubleArray = DoubleArray(0)
    @Volatile
    private var activeRouteProgressIdx: Int = 0

    /**
     * Sets or clears the active planned GPX route for map navigation and precomputes cumulative
     * suffix distance/ascent arrays once so remaining-route queries avoid repeated Haversine loops.
     */
    fun setPlannedRoute(name: String?, points: List<TrackPoint>) {
        if (points.size >= 2) {
            val suffixDist = DoubleArray(points.size)
            val suffixAsc = DoubleArray(points.size)
            for (i in points.size - 2 downTo 0) {
                val a = points[i]
                val b = points[i + 1]
                suffixDist[i] = suffixDist[i + 1] + calculateDistanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)
                val altA = a.altitudeMeters
                val altB = b.altitudeMeters
                val climb = if (altA != null && altB != null && altB > altA) (altB - altA) else 0.0
                suffixAsc[i] = suffixAsc[i + 1] + climb
            }
            plannedSuffixDistanceMeters = suffixDist
            plannedSuffixAscentMeters = suffixAsc
        } else {
            plannedSuffixDistanceMeters = DoubleArray(0)
            plannedSuffixAscentMeters = DoubleArray(0)
        }
        activeRouteProgressIdx = 0
        _plannedRouteName.value = name
        _plannedRoutePoints.value = points
        _isOffRoute.value = false
    }

    /**
     * Adds a new location fix, accumulates distance, and checks off-route deviation.
     * Protects accurate fixes from coarse cell-tower/Wi-Fi jumps while smoothly accepting
     * real satellite fixes under forest canopy (up to 22 m) so active treks never freeze.
     */
    fun addPoint(point: TrackPoint) {
        val incomingAcc = point.accuracyMeters
        val existingLoc = _currentLocation.value

        if (existingLoc != null) {
            val existingAcc = existingLoc.accuracyMeters
            val ageDeltaMs = point.timestampMillis - existingLoc.timestampMillis

            // 0. Reject out-of-order location fixes with older timestamps than the latest accepted point
            if (point.timestampMillis > 0L && existingLoc.timestampMillis > 0L && ageDeltaMs < 0L) {
                return
            }

            // 1. Short-term guard (8 s) against overwriting a fresh <=10m fix with a less accurate estimate (>10m)
            if (incomingAcc > 10.0f && existingAcc <= 10.0f && ageDeltaMs in 0..8_000L) {
                return
            }

            // 1b. Medium-term multipath guard (20 s) against local >2x accuracy spikes while stationary/slow
            // (does not block genuine travel into a forest canyon where displacement exceeds the local error radius)
            val isStationaryOrSlow = point.speedMps == null || point.speedMps < 1.0f
            if (isStationaryOrSlow &&
                existingAcc in 0.1f..8.0f &&
                incomingAcc > 12.0f &&
                incomingAcc > existingAcc * 2.0f &&
                ageDeltaMs in 0..20_000L
            ) {
                val jumpMeters = calculateDistanceMeters(
                    existingLoc.latitude, existingLoc.longitude,
                    point.latitude, point.longitude
                )
                if (jumpMeters <= incomingAcc * 2.0) {
                    return
                }
            }

            // 2. Long-term guard (3 min) against coarse non-satellite cell-tower jumps (> 25 m)
            if (incomingAcc > 25.0f && existingAcc <= 22.0f && ageDeltaMs in 0..180_000L) {
                return
            }
        }

        val stabilizedPoint = if (existingLoc != null &&
            existingLoc.accuracyMeters > 10.0f &&
            incomingAcc in 10.01f..25.0f &&
            incomingAcc >= existingLoc.accuracyMeters - 2.0f &&
            (point.speedMps == null || point.speedMps < 0.8f) &&
            (point.timestampMillis - existingLoc.timestampMillis) in 1L..15_000L
        ) {
            val driftMeters = calculateDistanceMeters(
                existingLoc.latitude, existingLoc.longitude,
                point.latitude, point.longitude
            )
            val uncertaintyRadius = maxOf(existingLoc.accuracyMeters, incomingAcc).toDouble()
            if (driftMeters <= uncertaintyRadius) {
                // Inverse-variance blend dampens indoor/urban-canyon multipath ping-pong toward the true centroid
                val oldVar = existingLoc.accuracyMeters.toDouble() * existingLoc.accuracyMeters.toDouble()
                val newVar = incomingAcc.toDouble() * incomingAcc.toDouble()
                val newWeight = (oldVar / (oldVar + newVar)).coerceIn(0.2, 0.5)
                val oldWeight = 1.0 - newWeight
                point.copy(
                    latitude = existingLoc.latitude * oldWeight + point.latitude * newWeight,
                    longitude = existingLoc.longitude * oldWeight + point.longitude * newWeight
                )
            } else {
                point
            }
        } else {
            point
        }

        val enrichedPoint = if (_currentAltitudeMeters.value != null) {
            stabilizedPoint.copy(altitudeMeters = _currentAltitudeMeters.value)
        } else {
            stabilizedPoint
        }

        // Update live map cursor for every valid satellite fix (including forest canopy up to 25 m)
        if (incomingAcc <= 25.0f || _currentLocation.value == null) {
            _currentLocation.value = enrichedPoint
        }

        // Check deviation from the planned GPX route (> 60 meters from nearest route segment = off-route)
        val route = _plannedRoutePoints.value
        if (route.isNotEmpty() && incomingAcc <= 25.0f) {
            val minDistanceToRoute = calculateMinDistanceToRouteMeters(
                enrichedPoint.latitude,
                enrichedPoint.longitude,
                route
            )
            _isOffRoute.value = minDistanceToRoute > 60.0
        } else if (route.isEmpty()) {
            _isOffRoute.value = false
        }

        if (!_isTracking.value) return

        // Accept satellite fixes up to 22 m into the recorded GPX track (covers dense forest and deep valleys)
        if (incomingAcc > 22.0f) {
            return
        }

        val currentTrack = chunkedTrackPoints
        val previous = if (currentTrack.isEmpty()) null else currentTrack[currentTrack.size - 1]
        if (previous != null) {
            val delta = calculateDistanceMeters(
                previous.latitude, previous.longitude,
                enrichedPoint.latitude, enrichedPoint.longitude
            )
            // Filter stationary GPS jitter (< 1.5 meters)
            if (delta < 1.5) return

            // Reject extreme multipath GPS teleportation spikes (> 35 m/s over >= 1 s intervals)
            if (enrichedPoint.timestampMillis > 0L && previous.timestampMillis > 0L) {
                val dtSec = (enrichedPoint.timestampMillis - previous.timestampMillis) / 1000.0
                if (dtSec in 1.0..30.0 && (delta / dtSec) > 35.0) {
                    return
                }
            }
            _totalDistanceMeters.value += delta
        }

        chunkedTrackPoints = currentTrack.append(enrichedPoint)
        _trackPoints.value = chunkedTrackPoints
    }

    /**
     * Resets all tracking state for a new hike.
     */
    fun clearTrack() {
        _isTracking.value = false
        chunkedTrackPoints = ChunkedTrackList.EMPTY
        _trackPoints.value = chunkedTrackPoints
        _totalDistanceMeters.value = 0.0
        _totalAscentMeters.value = 0.0
        _currentAltitudeMeters.value = null
        referenceAltitudeForAscent = null
        _recordingStartMillis.value = 0L
        _currentLocation.value = null
        _lastSavedSummary.value = null
        _plannedRouteName.value = null
        _plannedRoutePoints.value = emptyList()
        plannedSuffixDistanceMeters = DoubleArray(0)
        plannedSuffixAscentMeters = DoubleArray(0)
        activeRouteProgressIdx = 0
        _isOffRoute.value = false
        _pendingCameraFocus.value = null
    }

    /**
     * Computes the perpendicular distance from point [lat], [lon] to polyline [route] (Point-to-Segment Cross-Track Distance).
     * Prevents false "Off route" alerts on long straight forest segments between two GPX vertices.
     */
    fun calculateMinDistanceToRouteMeters(
        lat: Double,
        lon: Double,
        route: List<TrackPoint>
    ): Double {
        if (route.isEmpty()) return Double.MAX_VALUE
        if (route.size == 1) {
            return calculateDistanceMeters(lat, lon, route[0].latitude, route[0].longitude)
        }
        val metersPerDegLon = 111319.5 * cos(Math.toRadians(lat))
        var minDistSq = Double.POSITIVE_INFINITY
        for (i in 0 until route.size - 1) {
            val a = route[i]
            val b = route[i + 1]
            val dSq = calculateDistanceToSegmentSquaredMeters(
                lat, lon, a.latitude, a.longitude, b.latitude, b.longitude, metersPerDegLon
            )
            if (dSq < minDistSq) {
                minDistSq = dSq
                if (minDistSq == 0.0) return 0.0
            }
        }
        return sqrt(minDistSq)
    }

    /**
     * Distance from point P(lat, lon) to line segment AB in local planar projection (in meters).
     */
    fun calculateDistanceToSegmentMeters(
        pLat: Double, pLon: Double,
        aLat: Double, aLon: Double,
        bLat: Double, bLon: Double
    ): Double {
        val metersPerDegLon = 111319.5 * cos(Math.toRadians(pLat))
        return sqrt(
            calculateDistanceToSegmentSquaredMeters(pLat, pLon, aLat, aLon, bLat, bLon, metersPerDegLon)
        )
    }

    private fun calculateDistanceToSegmentSquaredMeters(
        pLat: Double, pLon: Double,
        aLat: Double, aLon: Double,
        bLat: Double, bLon: Double,
        metersPerDegLon: Double
    ): Double {
        val metersPerDegLat = 111132.0
        val ax = (aLon - pLon) * metersPerDegLon
        val ay = (aLat - pLat) * metersPerDegLat
        val bx = (bLon - pLon) * metersPerDegLon
        val by = (bLat - pLat) * metersPerDegLat

        val dx = bx - ax
        val dy = by - ay
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-6) {
            return ax * ax + ay * ay
        }
        // Projection of origin P(0,0) onto segment AB: t = -(A · (B - A)) / |B - A|^2
        val t = (-(ax * dx + ay * dy) / lenSq).coerceIn(0.0, 1.0)
        val projX = ax + t * dx
        val projY = ay + t * dy
        return projX * projX + projY * projY
    }

    /**
     * Haversine formula for great-circle distance on the Earth's ellipsoid (in meters).
     */
    fun calculateDistanceMeters(
        lat1: Double, lon1: Double,
        lat2: Double, lon2: Double
    ): Double {
        val earthRadiusMeters = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)

        val a = (sin(dLat / 2).pow(2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
                sin(dLon / 2).pow(2)).coerceIn(0.0, 1.0)

        val c = 2 * atan2(sqrt(a), sqrt(1.0 - a))
        return earthRadiusMeters * c
    }

    /**
     * Computes forward azimuth (0..360°) from (lat1, lon1) to (lat2, lon2).
     */
    fun calculateBearingDegrees(
        lat1: Double, lon1: Double,
        lat2: Double, lon2: Double
    ): Float {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lon2 - lon1)
        val y = sin(dLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
        val theta = Math.toDegrees(atan2(y, x))
        return ((theta + 360.0) % 360.0).toFloat()
    }

    /**
     * Computes remaining distance (km) and remaining positive ascent (m) along the active planned GPX route
     * using precomputed suffix tables, while tracking forward progress along loop / out-and-back routes
     * so standing near a shared start/finish trailhead does not prematurely snap to index `N-1` (0.0 km).
     */
    fun calculateRemainingRouteStats(currentLat: Double, currentLon: Double): Pair<Double, Int>? {
        val route = _plannedRoutePoints.value
        val suffixDist = plannedSuffixDistanceMeters
        val suffixAsc = plannedSuffixAscentMeters
        if (route.size < 2 || suffixDist.size != route.size || suffixAsc.size != route.size) return null

        val cosLat = cos(Math.toRadians(currentLat))
        val metersPerDegLat = 111132.0
        val metersPerDegLon = 111319.5 * cosLat

        val totalRouteMeters = suffixDist[0]
        val clampedProgressIdx = activeRouteProgressIdx.coerceIn(0, route.lastIndex)
        val progressAlongMeters = totalRouteMeters - suffixDist[clampedProgressIdx]
        val windowMinMeters = progressAlongMeters - 150.0
        val windowMaxMeters = progressAlongMeters + 600.0

        var globalClosestIdx = 0
        var globalMinDistSq = Double.POSITIVE_INFINITY
        var windowClosestIdx = -1
        var windowMinDistSq = Double.POSITIVE_INFINITY

        for (i in route.indices) {
            val pt = route[i]
            val dy = (pt.latitude - currentLat) * metersPerDegLat
            val dx = (pt.longitude - currentLon) * metersPerDegLon
            val distSq = dx * dx + dy * dy
            if (distSq < globalMinDistSq) {
                globalMinDistSq = distSq
                globalClosestIdx = i
            }
            val alongMeters = totalRouteMeters - suffixDist[i]
            if (alongMeters in windowMinMeters..windowMaxMeters && distSq < windowMinDistSq) {
                windowMinDistSq = distSq
                windowClosestIdx = i
            }
        }

        // Prefer the local along-route progress window whenever the hiker is within 50 m of it
        // (protects loop trailheads, figure-8 crossings, and out-and-back summits), falling back
        // to a global snap if the hiker joins the route mid-way or shortcuts > 600 m ahead.
        val chosenIdx: Int
        val chosenDistSq: Double
        if (windowClosestIdx >= 0 && windowMinDistSq <= 50.0 * 50.0) {
            chosenIdx = windowClosestIdx
            chosenDistSq = windowMinDistSq
        } else {
            chosenIdx = globalClosestIdx
            chosenDistSq = globalMinDistSq
        }

        if (chosenDistSq <= 80.0 * 80.0) {
            activeRouteProgressIdx = chosenIdx
        }

        return (suffixDist[chosenIdx] / 1000.0) to suffixAsc[chosenIdx].roundToInt()
    }
}
