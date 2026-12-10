package cz.offgrid.maps.data.tracking

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import cz.offgrid.maps.domain.model.TrackPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Battery-efficient hybrid heading (compass + GPS course) manager for Wear OS.
 *
 * Heading architecture:
 * 1. Runs exclusively while the screen is interactive (`start()` in `ON_RESUME`, `stop()` in `ON_PAUSE`) -> 0 mW screen-off draw.
 * 2. Steep wrist pitch (> ~58 deg toward/away from eyes) uses `rotationMatrix[7]` (`sin(pitch)`) with hysteresis
 *    (0.85 / 0.78) so sideways wrist roll never skews the heading 90 degrees while steep pitch stays aligned with line of sight.
 * 3. Applies true-north magnetic declination via `GeomagneticField` (recomputed only when moving > ~25 km)
 *    and circular exponential smoothing (EMA) with a 1.5 deg deadband at ~12.5 Hz.
 * 4. Hybrid GPS course fusion: while actively walking outdoors (`speed >= 1.1 m/s`, `accuracy <= 12 m`) with a valid
 *    GPS bearing, locks onto the satellite course so magnetic straps, trekking poles, or wrist angle cannot skew the arrow;
 *    seamlessly reverts to the magnetometer compass when stopping at a crossroads.
 */
class CompassSensorManager(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    // Rotation Vector runs on the low-power hardware SensorHub and provides responsive heading updates.
    // Because we unregister in ON_PAUSE, it consumes 0 mW while the screen is off.
    private val rotationSensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR)

    private val _azimuthDegrees = MutableStateFlow(0f)
    val azimuthDegrees: StateFlow<Float> = _azimuthDegrees.asStateFlow()

    private val _isCompassReliable = MutableStateFlow(true)
    val isCompassReliable: StateFlow<Boolean> = _isCompassReliable.asStateFlow()

    private val rotationMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    private var lastUpdateMillis = 0L
    // 0 = normal/horizontal (+Y), +1 = steeply pitched toward eyes (-Z forward), -1 = pitched downward (+Z forward)
    private var tiltRemapMode = 0
    private var hasHeadingSample = false
    private var smoothedHeadingDeg = 0f

    // Cached magnetic declination (degrees East positive) to align magnetic north with true map north
    private var magneticDeclinationDeg = 0f
    private var lastDeclinationLat = Double.NaN
    private var lastDeclinationLon = Double.NaN

    // Hybrid GPS bearing lock state (engaged while walking outdoors with reliable satellite course)
    private var lastGpsBearingUpdateMs = 0L

    fun start() {
        rotationSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stop() {
        sensorManager.unregisterListener(this)
    }

    /**
     * Feeds the latest GPS fix to:
     * 1. Keep cached true-north magnetic declination up to date.
     * 2. Engage smooth GPS course heading when walking outdoors (`speed >= 1.1 m/s`, `accuracy <= 12 m`),
     *    or release immediately back to the compass when the hiker stops (`speed < 0.6 m/s`).
     */
    fun updateLocationForHeading(point: TrackPoint?, nowMs: Long = System.currentTimeMillis()) {
        if (point == null) return

        updateMagneticDeclinationIfNeeded(
            lat = point.latitude,
            lon = point.longitude,
            altMeters = point.altitudeMeters ?: 0.0,
            timeMs = if (point.timestampMillis > 0L) point.timestampMillis else nowMs
        )

        val speed = point.speedMps
        val bearing = point.bearingDegrees
        val hasValidSatelliteFix = point.accuracyMeters in 0.1f..HYBRID_GPS_MAX_ACCURACY_METERS

        if (hasValidSatelliteFix &&
            speed != null && speed >= HYBRID_GPS_MIN_SPEED_MPS &&
            bearing != null && bearing.isFinite()
        ) {
            lastGpsBearingUpdateMs = nowMs
            _isCompassReliable.value = true
            applySmoothedHeading(
                targetDeg = normalizeDegrees(bearing),
                alpha = GPS_BEARING_SMOOTHING_ALPHA,
                nowMs = nowMs,
                enforceRateLimit = false
            )
        } else if (speed != null && speed < HYBRID_GPS_RELEASE_SPEED_MPS) {
            // Hiker slowed to a stop -> immediately hand heading back to the compass for crossroads orientation
            lastGpsBearingUpdateMs = 0L
        }
    }

    internal fun isUsingGpsBearing(nowMs: Long = System.currentTimeMillis()): Boolean {
        return lastGpsBearingUpdateMs > 0L && (nowMs - lastGpsBearingUpdateMs) in 0L..HYBRID_GPS_HOLD_MS
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val type = event?.sensor?.type ?: return
        if (type != Sensor.TYPE_ROTATION_VECTOR && type != Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR) return

        val now = System.currentTimeMillis()
        if (now - lastUpdateMillis < MIN_UPDATE_INTERVAL_MS) return // ~12.5 Hz cap for smooth heading rotation
        if (isUsingGpsBearing(now)) return // While hiking at speed, GPS course overrides wrist magnetometer noise

        SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)

        // Use the vertical (Up) component of the watch's 12-o'clock axis (rotationMatrix[7] = sin(pitch))
        // instead of rotationMatrix[8] so sideways wrist roll never falsely triggers remapping and skews heading 90 deg.
        // In Android's remapCoordinateSystem(inR, AXIS_X, AXIS_Z), mapping old Y -> new Z aligns new Y with old -Z
        // (pointing straight forward through the back of the watch along the user's line of sight).
        val yUp = rotationMatrix[7]
        tiltRemapMode = when (tiltRemapMode) {
            1 -> if (yUp > STEEP_PITCH_EXIT_THRESHOLD) 1 else 0
            -1 -> if (yUp < -STEEP_PITCH_EXIT_THRESHOLD) -1 else 0
            else -> when {
                yUp > STEEP_PITCH_ENTER_THRESHOLD -> 1
                yUp < -STEEP_PITCH_ENTER_THRESHOLD -> -1
                else -> 0
            }
        }

        val activeMatrix = when (tiltRemapMode) {
            1 -> {
                SensorManager.remapCoordinateSystem(
                    rotationMatrix,
                    SensorManager.AXIS_X,
                    SensorManager.AXIS_Z,
                    remappedMatrix
                )
                remappedMatrix
            }
            -1 -> {
                SensorManager.remapCoordinateSystem(
                    rotationMatrix,
                    SensorManager.AXIS_X,
                    SensorManager.AXIS_MINUS_Z,
                    remappedMatrix
                )
                remappedMatrix
            }
            else -> rotationMatrix
        }

        SensorManager.getOrientation(activeMatrix, orientationAngles)

        val magneticAzimuthDeg = Math.toDegrees(orientationAngles[0].toDouble()).toFloat()
        val trueAzimuthDeg = normalizeDegrees(magneticAzimuthDeg + magneticDeclinationDeg)

        applySmoothedHeading(
            targetDeg = trueAzimuthDeg,
            alpha = COMPASS_SMOOTHING_ALPHA,
            nowMs = now,
            enforceRateLimit = true
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        val type = sensor?.type ?: return
        if (type != Sensor.TYPE_ROTATION_VECTOR && type != Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR) return
        _isCompassReliable.value = accuracy != SensorManager.SENSOR_STATUS_UNRELIABLE || isUsingGpsBearing()
    }

    private fun applySmoothedHeading(
        targetDeg: Float,
        alpha: Float,
        nowMs: Long,
        enforceRateLimit: Boolean
    ) {
        if (!hasHeadingSample) {
            hasHeadingSample = true
            smoothedHeadingDeg = targetDeg
            lastUpdateMillis = nowMs
            _azimuthDegrees.value = targetDeg
            return
        }

        val rawDelta = computeShortestAngleDelta(smoothedHeadingDeg, targetDeg)
        val nextSmoothed = normalizeDegrees(smoothedHeadingDeg + rawDelta * alpha)
        smoothedHeadingDeg = nextSmoothed

        val outputDelta = abs(computeShortestAngleDelta(_azimuthDegrees.value, nextSmoothed))
        if (outputDelta >= OUTPUT_DEADBAND_DEGREES) {
            if (enforceRateLimit) {
                lastUpdateMillis = nowMs
            }
            _azimuthDegrees.value = nextSmoothed
        }
    }

    private fun updateMagneticDeclinationIfNeeded(lat: Double, lon: Double, altMeters: Double, timeMs: Long) {
        if (!lat.isFinite() || !lon.isFinite()) return
        val needsRefresh = lastDeclinationLat.isNaN() ||
            abs(lat - lastDeclinationLat) >= DECLINATION_REFRESH_DEGREES ||
            abs(lon - lastDeclinationLon) >= DECLINATION_REFRESH_DEGREES
        if (!needsRefresh) return

        try {
            val field = GeomagneticField(
                lat.toFloat(),
                lon.toFloat(),
                altMeters.toFloat(),
                timeMs
            )
            if (field.declination.isFinite()) {
                magneticDeclinationDeg = field.declination
                lastDeclinationLat = lat
                lastDeclinationLon = lon
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val MIN_UPDATE_INTERVAL_MS = 80L
        private const val OUTPUT_DEADBAND_DEGREES = 1.5f
        private const val COMPASS_SMOOTHING_ALPHA = 0.28f
        private const val GPS_BEARING_SMOOTHING_ALPHA = 0.45f
        private const val STEEP_PITCH_ENTER_THRESHOLD = 0.85f
        private const val STEEP_PITCH_EXIT_THRESHOLD = 0.78f
        private const val DECLINATION_REFRESH_DEGREES = 0.25

        internal const val HYBRID_GPS_MIN_SPEED_MPS = 1.1f
        internal const val HYBRID_GPS_RELEASE_SPEED_MPS = 0.6f
        internal const val HYBRID_GPS_MAX_ACCURACY_METERS = 12.0f
        internal const val HYBRID_GPS_HOLD_MS = 4500L

        internal fun normalizeDegrees(deg: Float): Float {
            return ((deg % 360f) + 360f) % 360f
        }

        /**
         * Returns the signed shortest angular difference (`toDeg - fromDeg`) normalized to `(-180, +180]`.
         */
        internal fun computeShortestAngleDelta(fromDeg: Float, toDeg: Float): Float {
            var delta = (toDeg - fromDeg) % 360f
            if (delta > 180f) delta -= 360f
            if (delta <= -180f) delta += 360f
            return delta
        }
    }
}
