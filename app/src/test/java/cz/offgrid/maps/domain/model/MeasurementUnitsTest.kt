package cz.offgrid.maps.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class MeasurementUnitsTest {

    @Test
    fun unitPreference_cyclesAndParsesStorageKeysSafely() {
        assertEquals(UnitPreference.METRIC, UnitPreference.AUTO.next())
        assertEquals(UnitPreference.IMPERIAL, UnitPreference.METRIC.next())
        assertEquals(UnitPreference.AUTO, UnitPreference.IMPERIAL.next())

        assertEquals(UnitPreference.AUTO, UnitPreference.fromStorageKey(null))
        assertEquals(UnitPreference.AUTO, UnitPreference.fromStorageKey(""))
        assertEquals(UnitPreference.AUTO, UnitPreference.fromStorageKey("unknown"))
        assertEquals(UnitPreference.METRIC, UnitPreference.fromStorageKey("metric"))
        assertEquals(UnitPreference.IMPERIAL, UnitPreference.fromStorageKey("imperial"))
    }

    @Test
    fun resolveSystem_andIsImperialCountry_matchExpectedDefaults() {
        assertTrue(UnitFormatter.isImperialCountry(Locale.US))
        assertTrue(UnitFormatter.isImperialCountry(Locale("en", "LR")))
        assertTrue(UnitFormatter.isImperialCountry(Locale("my", "MM")))
        assertFalse(UnitFormatter.isImperialCountry(Locale("cs", "CZ")))
        assertFalse(UnitFormatter.isImperialCountry(Locale.GERMANY))
        assertFalse(UnitFormatter.isImperialCountry(Locale.UK))
        assertFalse(UnitFormatter.isImperialCountry(Locale.CANADA))

        assertEquals(UnitSystem.IMPERIAL, UnitFormatter.resolveSystem(UnitPreference.AUTO, deviceUsesImperial = true))
        assertEquals(UnitSystem.METRIC, UnitFormatter.resolveSystem(UnitPreference.AUTO, deviceUsesImperial = false))
        assertEquals(UnitSystem.METRIC, UnitFormatter.resolveSystem(UnitPreference.METRIC, deviceUsesImperial = true))
        assertEquals(UnitSystem.IMPERIAL, UnitFormatter.resolveSystem(UnitPreference.IMPERIAL, deviceUsesImperial = false))
    }

    @Test
    fun formatElevation_convertsMetersAndGuardsNonFiniteValues() {
        assertEquals("1603 m", UnitFormatter.formatElevation(1603.4, UnitSystem.METRIC))
        assertEquals("5260 ft", UnitFormatter.formatElevation(1603.2, UnitSystem.IMPERIAL))
        assertEquals("-10 m", UnitFormatter.formatElevation(-10.0, UnitSystem.METRIC))
        assertEquals("0 m", UnitFormatter.formatElevation(Double.NaN, UnitSystem.METRIC))
        assertEquals("0 ft", UnitFormatter.formatElevation(Double.POSITIVE_INFINITY, UnitSystem.IMPERIAL))
    }

    @Test
    fun formatTrackDistance_formatsKilometersAndMilesWithClamping() {
        assertEquals("5.00 km", UnitFormatter.formatTrackDistance(5_000.0, UnitSystem.METRIC))
        assertEquals("5.0 km", UnitFormatter.formatTrackDistance(5_000.0, UnitSystem.METRIC, decimals = 1))
        assertEquals("1.00 mi", UnitFormatter.formatTrackDistance(UnitFormatter.METERS_PER_MILE, UnitSystem.IMPERIAL))
        assertEquals("3.1 mi", UnitFormatter.formatTrackDistance(5_000.0, UnitSystem.IMPERIAL, decimals = 1))
        assertEquals("0.00 km", UnitFormatter.formatTrackDistance(-42.0, UnitSystem.METRIC))
        assertEquals("0.00 mi", UnitFormatter.formatTrackDistance(Double.NaN, UnitSystem.IMPERIAL))
    }

    @Test
    fun formatShortDistance_switchesThresholdsCleanlyInBothSystems() {
        assertEquals("450 m", UnitFormatter.formatShortDistance(450.2, UnitSystem.METRIC))
        assertEquals("1.0 km", UnitFormatter.formatShortDistance(1_000.0, UnitSystem.METRIC))
        assertEquals("12.4 km", UnitFormatter.formatShortDistance(12_360.0, UnitSystem.METRIC))

        // 100 m ~= 328 ft (< 1000 ft)
        assertEquals("328 ft", UnitFormatter.formatShortDistance(100.0, UnitSystem.IMPERIAL))
        // 350 m ~= 1148 ft (>= 1000 ft -> 0.2 mi)
        assertEquals("0.2 mi", UnitFormatter.formatShortDistance(350.0, UnitSystem.IMPERIAL))
        // 18 km ~= 11.18 mi (>= 10 mi -> rounded integer miles)
        assertEquals("11 mi", UnitFormatter.formatShortDistance(18_000.0, UnitSystem.IMPERIAL))
        assertEquals("0 ft", UnitFormatter.formatShortDistance(-5.0, UnitSystem.IMPERIAL))
    }

    @Test
    fun formatNearbyAndOffRoute_andScaleBarSteps_andPreferenceLabels() {
        assertEquals("15 km", UnitFormatter.formatNearbyDistance(14_900.0, UnitSystem.METRIC))
        assertEquals("9 mi", UnitFormatter.formatNearbyDistance(14_900.0, UnitSystem.IMPERIAL))

        assertEquals("60 m", UnitFormatter.formatOffRouteThreshold(60.0, UnitSystem.METRIC))
        // 60 m ~= 196.85 ft -> rounds cleanly to nearest 10 ft ("200 ft")
        assertEquals("200 ft", UnitFormatter.formatOffRouteThreshold(60.0, UnitSystem.IMPERIAL))

        val (metricMeters, metricLabel) = UnitFormatter.pickScaleBarStep(480.0, UnitSystem.METRIC)
        assertEquals(500.0, metricMeters, 0.001)
        assertEquals("500 m", metricLabel)

        val (impMeters, impLabel) = UnitFormatter.pickScaleBarStep(800.0, UnitSystem.IMPERIAL)
        assertEquals(0.5 * UnitFormatter.METERS_PER_MILE, impMeters, 0.01)
        assertEquals("0.5 mi", impLabel)

        val (impSmallMeters, impSmallLabel) = UnitFormatter.pickScaleBarStep(60.0, UnitSystem.IMPERIAL)
        assertEquals(200.0 / UnitFormatter.FEET_PER_METER, impSmallMeters, 0.01)
        assertEquals("200 ft", impSmallLabel)

        assertEquals("Auto (km, m)", UnitFormatter.formatPreferenceLabel(UnitPreference.AUTO, UnitSystem.METRIC))
        assertEquals("Auto (mi, ft)", UnitFormatter.formatPreferenceLabel(UnitPreference.AUTO, UnitSystem.IMPERIAL))
        assertEquals("Metric (km, m)", UnitFormatter.formatPreferenceLabel(UnitPreference.METRIC, UnitSystem.METRIC))
        assertEquals("Imperial (mi, ft)", UnitFormatter.formatPreferenceLabel(UnitPreference.IMPERIAL, UnitSystem.IMPERIAL))
    }
}
