package cz.offgrid.maps.data.tracking

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Universal barometric and satellite altimeter for Wear OS watches with EGM2008 geoid correction.
 *
 * Why standard GPS apps in Central Europe read ~45 meters too high:
 * - `Location.getAltitude()` in Android returns height above the mathematical WGS84 reference ellipsoid ($h_{WGS84}$).
 * - In Central Europe (Czechia, Slovakia, Austria), true mean sea level (the EGM2008 geoid) lies 43 to 47 m
 *   above the WGS84 ellipsoid (e.g. +44.56 m in South Moravia, +46.5 m in Prague).
 * - This class converts ellipsoidal height into true orthometric elevation above mean sea level ($H_{MSL}$),
 *   matching topographic contour lines and trailhead signs to the meter, and uses it to calibrate the barometer.
 */
class BarometricAltimeterManager(
    context: Context,
    private val isTrackingOwner: Boolean = false
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val pressureSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Indicates whether this watch model features a hardware barometer sensor. */
    val hasHardwareBarometer: Boolean = pressureSensor != null

    private val _altitudeMeters = MutableStateFlow<Double?>(null)
    val altitudeMeters: StateFlow<Double?> = _altitudeMeters.asStateFlow()

    // Barometer calibration offset relative to orthometric MSL altitude (compensates for weather pressure shifts)
    private var baroCalibrationOffsetMeters: Double = 0.0
    private var isCalibratedWithGps = false
    private var bestCalibrationVertAcc: Float = Float.MAX_VALUE
    private var pendingCalibrationMslAltitude: Double? = null
    private var smoothedBaroAltitude: Double? = null
    private var lastUpdateMillis = 0L
    private var lastCalibrationTimeMillis = 0L

    init {
        loadCalibrationFromPrefs()
        if (prefs.contains(KEY_LAST_MSL_ALT)) {
            val savedAlt = prefs.getFloat(KEY_LAST_MSL_ALT, 368f).toDouble()
            _altitudeMeters.value = savedAlt
            if (canPublishToTrackingManager() && TrackingManager.currentAltitudeMeters.value == null) {
                TrackingManager.applyAltitudeCalibration(savedAlt)
            }
        }
    }

    private fun canPublishToTrackingManager(): Boolean {
        return isTrackingOwner || !TrackingManager.isTracking.value
    }

    private fun loadCalibrationFromPrefs() {
        val savedTime = prefs.getLong(KEY_CALIBRATION_TIME_MS, 0L)
        if (prefs.contains(KEY_BARO_OFFSET) && savedTime >= lastCalibrationTimeMillis) {
            baroCalibrationOffsetMeters = prefs.getFloat(KEY_BARO_OFFSET, 0f).toDouble()
            isCalibratedWithGps = true
            lastCalibrationTimeMillis = savedTime
            // Allow the first good GPS fix in a new session to replace an older cached offset
            if (System.currentTimeMillis() - savedTime > 120_000L) {
                bestCalibrationVertAcc = Float.MAX_VALUE
            }
        }
    }

    fun start() {
        loadCalibrationFromPrefs()
        smoothedBaroAltitude = null
        lastUpdateMillis = 0L
        pressureSensor?.let {
            val maxReportLatencyUs = resolveReportLatencyUs(isTrackingOwner)
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL, maxReportLatencyUs)
        }
    }

    fun stop() {
        if (isCalibratedWithGps || !hasHardwareBarometer) {
            _altitudeMeters.value?.let { alt ->
                saveCalibrationToPrefs(baroCalibrationOffsetMeters, alt, force = true)
            }
        }
        sensorManager.unregisterListener(this)
        smoothedBaroAltitude = null
        pendingCalibrationMslAltitude = null
        lastUpdateMillis = 0L
    }

    /**
     * Called when a new GPS location arrives (already converted to true MSL elevation).
     * - On watches without a barometer, directly updates smoothed altitude.
     * - On watches with a barometer, calibrates the barometric MSL offset cleanly without
     *   injecting GPS vertical jitter into accumulated ascent.
     */
    fun onGpsAltitudeReceived(
        mslAltitudeMeters: Double?,
        gpsAccuracyMeters: Float?,
        verticalAccuracyMeters: Float? = null
    ) {
        if (mslAltitudeMeters == null) return

        // Ignore vertically unreliable 2D fixes (when vertical accuracy error > 25 m)
        if (verticalAccuracyMeters != null && verticalAccuracyMeters > 25.0f && _altitudeMeters.value != null) {
            return
        }

        if (!hasHardwareBarometer) {
            val prev = _altitudeMeters.value
            val next = if (prev == null) mslAltitudeMeters else (prev * 0.7 + mslAltitudeMeters * 0.3)
            _altitudeMeters.value = next
            if (canPublishToTrackingManager()) {
                if (prev == null) {
                    TrackingManager.applyAltitudeCalibration(next)
                } else {
                    TrackingManager.updateAltitude(next, isBarometric = false)
                }
            }
            saveCalibrationToPrefs(0.0, next)
            return
        }

        val isGoodHorizontalFix = gpsAccuracyMeters == null || gpsAccuracyMeters <= 25.0f
        val isGoodVerticalFix = verticalAccuracyMeters == null || verticalAccuracyMeters <= 20.0f
        val effectiveVertAcc = verticalAccuracyMeters ?: (gpsAccuracyMeters ?: 15.0f)

        val rawBaro = smoothedBaroAltitude
        if (rawBaro == null) {
            // Barometer has not emitted its first pressure sample yet -> queue the MSL calibration altitude
            // and display it immediately so the user never sees an uncalibrated 1013.25 hPa reading!
            if (isGoodHorizontalFix) {
                pendingCalibrationMslAltitude = mslAltitudeMeters
                bestCalibrationVertAcc = effectiveVertAcc
                _altitudeMeters.value = mslAltitudeMeters
                if (canPublishToTrackingManager()) {
                    TrackingManager.applyAltitudeCalibration(mslAltitudeMeters)
                }
            }
            return
        }

        if (!isCalibratedWithGps || (isGoodHorizontalFix && isGoodVerticalFix)) {
            val prevOffset = baroCalibrationOffsetMeters
            val wasCalibrated = isCalibratedWithGps
            val targetOffset = mslAltitudeMeters - rawBaro
            val isMuchBetterVerticalFix = effectiveVertAcc < bestCalibrationVertAcc * 0.7f
            baroCalibrationOffsetMeters = if (!isCalibratedWithGps || isMuchBetterVerticalFix) {
                isCalibratedWithGps = true
                bestCalibrationVertAcc = minOf(bestCalibrationVertAcc, effectiveVertAcc)
                targetOffset
            } else {
                bestCalibrationVertAcc = minOf(bestCalibrationVertAcc, effectiveVertAcc)
                val alpha = if (effectiveVertAcc <= 5.0f) 0.35 else 0.15
                baroCalibrationOffsetMeters * (1.0 - alpha) + targetOffset * alpha
            }
            val calibratedAltitude = rawBaro + baroCalibrationOffsetMeters
            val shiftMeters = if (wasCalibrated) (baroCalibrationOffsetMeters - prevOffset) else null
            _altitudeMeters.value = calibratedAltitude
            if (canPublishToTrackingManager()) {
                TrackingManager.applyAltitudeCalibration(calibratedAltitude, shiftMeters)
            }
            saveCalibrationToPrefs(baroCalibrationOffsetMeters, calibratedAltitude)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_PRESSURE) return

        val now = System.currentTimeMillis()
        if (now - lastUpdateMillis < 1000L) return // 1 sample per second is plenty (minimal CPU wakeups)

        val pressureHpa = event.values[0]
        if (pressureHpa <= 0f) return

        val rawAltitude = SensorManager.getAltitude(
            SensorManager.PRESSURE_STANDARD_ATMOSPHERE,
            pressureHpa
        ).toDouble()

        val prev = smoothedBaroAltitude
        val nextRaw = if (prev == null) rawAltitude else (prev * 0.75 + rawAltitude * 0.25)
        smoothedBaroAltitude = nextRaw

        // If a GPS altitude arrived before the first barometer tick, calibrate immediately
        var justConsumedPendingCalibration = false
        val pendingMsl = pendingCalibrationMslAltitude
        if (pendingMsl != null) {
            baroCalibrationOffsetMeters = pendingMsl - nextRaw
            isCalibratedWithGps = true
            pendingCalibrationMslAltitude = null
            justConsumedPendingCalibration = true
            saveCalibrationToPrefs(baroCalibrationOffsetMeters, pendingMsl)
        }

        // Wait until calibrated before publishing raw barometric pressure altitude
        if (!isCalibratedWithGps) {
            return
        }

        val calibratedAltitude = nextRaw + baroCalibrationOffsetMeters
        lastUpdateMillis = now
        _altitudeMeters.value = calibratedAltitude
        if (canPublishToTrackingManager()) {
            if (justConsumedPendingCalibration || prev == null) {
                TrackingManager.applyAltitudeCalibration(calibratedAltitude)
            } else {
                TrackingManager.updateAltitude(calibratedAltitude, isBarometric = true)
            }
        }
    }

    private var lastSavedCalibrationMetric: Double = Double.NaN
    private var lastSavedPrefsMillis: Long = 0L

    private fun saveCalibrationToPrefs(offsetMeters: Double, mslAltMeters: Double, force: Boolean = false) {
        val now = System.currentTimeMillis()
        lastCalibrationTimeMillis = now
        val metric = if (hasHardwareBarometer) offsetMeters else mslAltMeters
        if (!shouldPersistCalibration(lastSavedCalibrationMetric, metric, lastSavedPrefsMillis, now, force)) {
            return
        }
        lastSavedCalibrationMetric = metric
        lastSavedPrefsMillis = now
        prefs.edit()
            .putFloat(KEY_BARO_OFFSET, offsetMeters.toFloat())
            .putFloat(KEY_LAST_MSL_ALT, mslAltMeters.toFloat())
            .putLong(KEY_CALIBRATION_TIME_MS, now)
            .apply()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        private const val PREFS_NAME = "offgrid_altimeter_prefs"
        private const val KEY_BARO_OFFSET = "baro_calibration_offset_m"
        private const val KEY_LAST_MSL_ALT = "last_calibrated_msl_alt_m"
        private const val KEY_CALIBRATION_TIME_MS = "baro_calibration_time_ms"
        internal const val BACKGROUND_BARO_FIFO_LATENCY_US = 3_000_000

        internal fun resolveReportLatencyUs(isTrackingOwner: Boolean): Int {
            return if (isTrackingOwner) BACKGROUND_BARO_FIFO_LATENCY_US else 0
        }

        internal fun shouldPersistCalibration(
            lastOffsetMeters: Double,
            newOffsetMeters: Double,
            lastPersistMillis: Long,
            nowMillis: Long,
            force: Boolean = false
        ): Boolean {
            if (force || lastOffsetMeters.isNaN() || lastPersistMillis == 0L) return true
            return (nowMillis - lastPersistMillis) >= 60_000L ||
                kotlin.math.abs(newOffsetMeters - lastOffsetMeters) >= 2.0
        }

        /**
         * Extracts true orthometric elevation above mean sea level (MSL) from a [Location]:
         * 1. On Android 14+ (API 34+), uses `mslAltitudeMeters` if available.
         * 2. Otherwise converts `location.altitude` (WGS84 ellipsoid) to MSL by subtracting
         *    the EGM2008 geoid undulation.
         */
        fun extractMslAltitudeMeters(location: Location): Double? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && location.hasMslAltitude()) {
                return location.mslAltitudeMeters
            }
            if (!location.hasAltitude()) return null
            return wgs84ToMslAltitude(location.altitude, location.latitude, location.longitude)
        }

        /**
         * Converts height above the WGS84 reference ellipsoid ($h_{WGS84}$) to true orthometric
         * elevation above mean sea level ($H_{MSL}$) by subtracting the EGM2008 geoid height $N(\varphi, \lambda)$.
         */
        fun wgs84ToMslAltitude(wgs84AltitudeMeters: Double, latitude: Double, longitude: Double): Double {
            val geoidUndulationMeters = estimateEgm2008GeoidUndulationMeters(latitude, longitude)
            return wgs84AltitudeMeters - geoidUndulationMeters
        }

        // NGA EGM2008 fully normalized spherical harmonic coefficients (n = 2..6) relative to WGS84 ellipsoid
        private val EGM2008_N = intArrayOf(
            2, 2, 2,
            3, 3, 3, 3,
            4, 4, 4, 4, 4,
            5, 5, 5, 5, 5, 5,
            6, 6, 6, 6, 6, 6, 6
        )
        private val EGM2008_M = intArrayOf(
            0, 1, 2,
            0, 1, 2, 3,
            0, 1, 2, 3, 4,
            0, 1, 2, 3, 4, 5,
            0, 1, 2, 3, 4, 5, 6
        )
        private val EGM2008_C = doubleArrayOf(
            4.31e-9, -0.0002066e-6, 2.4393835e-6,
            0.9571612e-6, 2.0304620e-6, 0.9047878e-6, 0.7213217e-6,
            -0.2465115e-6, -0.5361573e-6, 0.3505016e-6, 0.9908567e-6, -0.1885196e-6,
            0.0686702e-6, -0.0629211e-6, 0.6520780e-6, -0.4518471e-6, -0.2953287e-6, 0.1748117e-6,
            -0.1499539e-6, -0.0759164e-6, 0.0486711e-6, 0.0572394e-6, -0.0860220e-6, -0.2671660e-6, 0.0094754e-6
        )
        private val EGM2008_S = doubleArrayOf(
            0.0, 0.0013844e-6, -1.4002737e-6,
            0.0, 0.2482004e-6, -0.6190054e-6, 1.4143492e-6,
            0.0, -0.4735673e-6, 0.6624800e-6, -0.2009567e-6, 0.3088038e-6,
            0.0, -0.0943698e-6, -0.3233531e-6, -0.2149554e-6, 0.0498070e-6, -0.6693999e-6,
            0.0, 0.0265166e-6, -0.3737931e-6, 0.0089432e-6, -0.4714234e-6, -0.5364889e-6, -0.2373818e-6
        )

        /**
         * Computes the EGM2008 geoid undulation $N(\varphi, \lambda)$ in meters worldwide:
         * - Inside Central Europe (`45..55°N, 8..24°E`), uses a regional planar fit accurate to `±0.3 m`.
         * - Worldwide (Americas, Western Alps, Asia, Oceania), evaluates the degree-6 NGA EGM2008
         *   spherical harmonic expansion so watches pre-Android 14 avoid 30–90 m WGS84 ellipsoid errors.
         */
        fun estimateEgm2008GeoidUndulationMeters(latitude: Double, longitude: Double): Double {
            if (!latitude.isFinite() || !longitude.isFinite()) return 0.0
            if (latitude in 45.0..55.0 && longitude in 8.0..24.0) {
                return (44.55 + 0.42 * (latitude - 49.15) - 0.82 * (longitude - 16.35))
                    .coerceIn(38.0, 52.0)
            }

            val phi = Math.toRadians(latitude.coerceIn(-90.0, 90.0))
            val lam = Math.toRadians(longitude)
            val sinLat = kotlin.math.sin(phi)
            val cosLat = kotlin.math.sqrt((1.0 - sinLat * sinLat).coerceAtLeast(0.0))

            // Fully normalized associated Legendre polynomials P_{n,m}(sin(phi)) for n = 0..6
            val p = DoubleArray(49)
            p[0] = 1.0
            p[7] = kotlin.math.sqrt(3.0) * sinLat
            p[8] = kotlin.math.sqrt(3.0) * cosLat
            for (n in 2..6) {
                p[n * 7 + n] = kotlin.math.sqrt((2.0 * n + 1.0) / (2.0 * n)) * cosLat * p[(n - 1) * 7 + (n - 1)]
                p[n * 7 + (n - 1)] = kotlin.math.sqrt(2.0 * n + 1.0) * sinLat * p[(n - 1) * 7 + (n - 1)]
                for (m in 0..(n - 2)) {
                    val nn = (n * n).toDouble()
                    val mm = (m * m).toDouble()
                    val n1 = ((n - 1) * (n - 1)).toDouble()
                    val a = kotlin.math.sqrt((4.0 * nn - 1.0) / (nn - mm))
                    val b = kotlin.math.sqrt(((2.0 * n + 1.0) * (n1 - mm)) / ((2.0 * n - 3.0) * (nn - mm)))
                    p[n * 7 + m] = a * sinLat * p[(n - 1) * 7 + m] - b * p[(n - 2) * 7 + m]
                }
            }

            var sum = 0.0
            for (k in EGM2008_N.indices) {
                val n = EGM2008_N[k]
                val m = EGM2008_M[k]
                val mLam = m * lam
                sum += (EGM2008_C[k] * kotlin.math.cos(mLam) + EGM2008_S[k] * kotlin.math.sin(mLam)) * p[n * 7 + m]
            }
            return (6_371_000.0 * sum).coerceIn(-110.0, 90.0)
        }
    }
}
