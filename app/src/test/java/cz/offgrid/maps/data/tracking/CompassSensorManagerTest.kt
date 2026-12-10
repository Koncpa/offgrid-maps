package cz.offgrid.maps.data.tracking

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import cz.offgrid.maps.domain.model.TrackPoint
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CompassSensorManagerTest {

    @Test
    fun startStopAndRotationEvents_computeAzimuthApplyDeadbandAndRemapSteepTilt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val shadowSm = Shadows.shadowOf(sensorManager)
        val rotationSensor = ShadowSensor.newInstance(Sensor.TYPE_ROTATION_VECTOR)
        shadowSm.addSensor(rotationSensor)

        val compass = CompassSensorManager(context)
        compass.start()
        assertTrue("Compass listener must register on start()", shadowSm.hasListener(compass))

        // 1. Flat watch rotated ~90 degrees around Z axis (sin(45 deg) = 0.7071)
        val half90 = Math.toRadians(45.0)
        val flatEastEvt = SensorEventBuilder.newBuilder()
            .setSensor(rotationSensor)
            .setValues(floatArrayOf(0f, 0f, (-sin(half90)).toFloat(), cos(half90).toFloat()))
            .build()
        compass.onSensorChanged(flatEastEvt)
        val az1 = compass.azimuthDegrees.value
        assertTrue("Expected non-zero azimuth after 90 deg rotation, was $az1", az1 in 80f..100f)

        // 2. Immediate follow-up (< 80 ms) must be rate-limited
        val immediateEvt = SensorEventBuilder.newBuilder()
            .setSensor(rotationSensor)
            .setValues(floatArrayOf(0f, 0f, 1f, 0f))
            .build()
        compass.onSensorChanged(immediateEvt)
        assertEquals("Rate limiter must ignore updates faster than 80 ms", az1, compass.azimuthDegrees.value, 0.01f)

        // 3. After > 80 ms, micro-tremor (< 1.5 deg) must be ignored by deadband
        Thread.sleep(90L)
        val half90Point5 = Math.toRadians(45.25)
        val tremorEvt = SensorEventBuilder.newBuilder()
            .setSensor(rotationSensor)
            .setValues(floatArrayOf(0f, 0f, (-sin(half90Point5)).toFloat(), cos(half90Point5).toFloat()))
            .build()
        compass.onSensorChanged(tremorEvt)
        assertEquals("1.5 deg deadband must filter micro-tremor", az1, compass.azimuthDegrees.value, 0.01f)

        // 4. Steep tilt toward user's face (90 deg around X -> inclinationZ < 0.45f triggers AXIS_MINUS_Z remap)
        Thread.sleep(90L)
        val tiltEvt = SensorEventBuilder.newBuilder()
            .setSensor(rotationSensor)
            .setValues(floatArrayOf(sin(half90).toFloat(), 0f, 0f, cos(half90).toFloat()))
            .build()
        compass.onSensorChanged(tiltEvt)
        assertTrue("Remapped azimuth must stay normalized in [0, 360)", compass.azimuthDegrees.value in 0f..360f)

        // 5. Unrelated sensor type must be ignored safely
        val pressureSensor = ShadowSensor.newInstance(Sensor.TYPE_PRESSURE)
        compass.onSensorChanged(
            SensorEventBuilder.newBuilder().setSensor(pressureSensor).setValues(floatArrayOf(1013f)).build()
        )

        compass.stop()
        assertFalse("Compass listener must unregister on stop()", shadowSm.hasListener(compass))
    }

    @Test
    fun steepWristTiltFacingNorth_doesNotFlip180DegreesBackwards() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val shadowSm = Shadows.shadowOf(sensorManager)
        val rotationSensor = ShadowSensor.newInstance(Sensor.TYPE_ROTATION_VECTOR)
        shadowSm.addSensor(rotationSensor)

        val compass = CompassSensorManager(context)
        // Tilt watch +70 deg toward eyes around East (+X) while still facing North (0 deg):
        // yUp = sin(70 deg) = 0.94 > 0.85 triggers AXIS_Z remap -> stays near 0 deg (North).
        val half70 = Math.toRadians(35.0)
        val steepNorthEvt = SensorEventBuilder.newBuilder()
            .setSensor(rotationSensor)
            .setValues(floatArrayOf(sin(half70).toFloat(), 0f, 0f, cos(half70).toFloat()))
            .build()
        compass.onSensorChanged(steepNorthEvt)

        val az = compass.azimuthDegrees.value
        val distFromNorth = abs(CompassSensorManager.computeShortestAngleDelta(0f, az))
        assertTrue("Steep tilt facing North must stay near 0 deg, not flip to 180 deg (was $az)", distFromNorth < 5f)
    }

    @Test
    fun sidewaysWristRoll70Degrees_keepsHeadingOnNorthInsteadOfSkewing90Degrees() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val shadowSm = Shadows.shadowOf(sensorManager)
        val rotationSensor = ShadowSensor.newInstance(Sensor.TYPE_ROTATION_VECTOR)
        shadowSm.addSensor(rotationSensor)

        val compass = CompassSensorManager(context)
        // Roll watch +70 deg sideways around its 12-o'clock (+Y) axis while still facing North (0 deg).
        // Old inclinationZ < 0.5f check falsely remapped this to ~270 deg (West, 90 deg error!).
        val half70 = Math.toRadians(35.0)
        val rollNorthEvt = SensorEventBuilder.newBuilder()
            .setSensor(rotationSensor)
            .setValues(floatArrayOf(0f, sin(half70).toFloat(), 0f, cos(half70).toFloat()))
            .build()
        compass.onSensorChanged(rollNorthEvt)

        val az = compass.azimuthDegrees.value
        val distFromNorth = abs(CompassSensorManager.computeShortestAngleDelta(0f, az))
        assertTrue("70 deg sideways wrist roll facing North must stay near 0 deg, not skew 90 deg (was $az)", distFromNorth < 5f)
    }

    @Test
    fun hybridGpsCourse_engagesWhileWalkingOutdoorsAndRevertsOnStop() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val shadowSm = Shadows.shadowOf(sensorManager)
        val rotationSensor = ShadowSensor.newInstance(Sensor.TYPE_ROTATION_VECTOR)
        shadowSm.addSensor(rotationSensor)

        val compass = CompassSensorManager(context)
        val t0 = System.currentTimeMillis()

        // Coarse indoor fix must NOT engage GPS bearing override
        compass.updateLocationForHeading(
            TrackPoint(49.19, 16.61, accuracyMeters = 18.0f, speedMps = 1.8f, bearingDegrees = 220f),
            nowMs = t0
        )
        assertFalse("Coarse >12m fix must not engage GPS bearing", compass.isUsingGpsBearing(t0))

        // Crisp outdoor walking fix (accuracy 5 m, speed 1.5 m/s, bearing 215 deg) engages hybrid GPS heading
        compass.updateLocationForHeading(
            TrackPoint(49.19, 16.61, accuracyMeters = 5.0f, speedMps = 1.5f, bearingDegrees = 215f),
            nowMs = t0 + 1000L
        )
        assertTrue("Walking outdoors with sharp fix must engage GPS bearing", compass.isUsingGpsBearing(t0 + 1000L))
        assertEquals(215f, compass.azimuthDegrees.value, 1.0f)

        // Magnetometer compass event during GPS hold window must be suppressed
        val half90 = Math.toRadians(45.0)
        val eastCompassEvt = SensorEventBuilder.newBuilder()
            .setSensor(rotationSensor)
            .setValues(floatArrayOf(0f, 0f, (-sin(half90)).toFloat(), cos(half90).toFloat()))
            .build()
        compass.onSensorChanged(eastCompassEvt)
        assertEquals("Compass noise must be suppressed while walking on GPS bearing", 215f, compass.azimuthDegrees.value, 1.0f)

        // Stopping at a crossroads (speed 0.2 m/s) immediately releases back to compass
        compass.updateLocationForHeading(
            TrackPoint(49.19, 16.61, accuracyMeters = 5.0f, speedMps = 0.2f, bearingDegrees = 215f),
            nowMs = t0 + 2000L
        )
        assertFalse("Stopping must release GPS bearing back to magnetometer compass", compass.isUsingGpsBearing(t0 + 2000L))
    }

    @Test
    fun shortestAngleDelta_handlesZero360WraparoundCleanly() {
        assertEquals(10f, CompassSensorManager.computeShortestAngleDelta(355f, 5f), 0.01f)
        assertEquals(-10f, CompassSensorManager.computeShortestAngleDelta(5f, 355f), 0.01f)
        assertEquals(180f, CompassSensorManager.computeShortestAngleDelta(0f, 180f), 0.01f)
        assertEquals(0f, CompassSensorManager.computeShortestAngleDelta(90f, 90f), 0.01f)
    }
}
