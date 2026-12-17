package cz.offgrid.maps.domain.model

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Resolved display unit system. All internal GPS math, map tiles, and GPX 1.1 files
 * strictly stay in SI metric units (meters); conversion happens exclusively at display time.
 */
enum class UnitSystem {
    METRIC,
    IMPERIAL
}

/**
 * User-selectable measurement unit preference persisted in app preferences.
 */
enum class UnitPreference(val storageKey: String) {
    AUTO("auto"),
    METRIC("metric"),
    IMPERIAL("imperial");

    fun next(): UnitPreference = when (this) {
        AUTO -> METRIC
        METRIC -> IMPERIAL
        IMPERIAL -> AUTO
    }

    companion object {
        fun fromStorageKey(key: String?): UnitPreference = when (key) {
            METRIC.storageKey -> METRIC
            IMPERIAL.storageKey -> IMPERIAL
            else -> AUTO
        }
    }
}

/**
 * Pure formatting helpers converting internal SI metric measurements into compact,
 * watch-friendly Metric (`m` / `km`) or Imperial (`ft` / `mi`) labels.
 */
object UnitFormatter {

    const val METERS_PER_MILE = 1609.344
    const val FEET_PER_METER = 3.280839895

    private val IMPERIAL_COUNTRIES = setOf("US", "LR", "MM")

    private val METRIC_SCALE_STEPS = listOf(
        20.0 to "20 m",
        50.0 to "50 m",
        100.0 to "100 m",
        200.0 to "200 m",
        500.0 to "500 m",
        1_000.0 to "1 km",
        2_000.0 to "2 km",
        5_000.0 to "5 km",
        10_000.0 to "10 km",
        20_000.0 to "20 km"
    )

    private val IMPERIAL_SCALE_STEPS = listOf(
        50.0 / FEET_PER_METER to "50 ft",
        100.0 / FEET_PER_METER to "100 ft",
        200.0 / FEET_PER_METER to "200 ft",
        500.0 / FEET_PER_METER to "500 ft",
        1_000.0 / FEET_PER_METER to "1000 ft",
        0.25 * METERS_PER_MILE to "0.25 mi",
        0.5 * METERS_PER_MILE to "0.5 mi",
        1.0 * METERS_PER_MILE to "1 mi",
        2.0 * METERS_PER_MILE to "2 mi",
        5.0 * METERS_PER_MILE to "5 mi",
        10.0 * METERS_PER_MILE to "10 mi"
    )

    fun isImperialCountry(locale: Locale = Locale.getDefault()): Boolean =
        locale.country.uppercase(Locale.US) in IMPERIAL_COUNTRIES

    fun resolveSystem(preference: UnitPreference, deviceUsesImperial: Boolean): UnitSystem = when (preference) {
        UnitPreference.METRIC -> UnitSystem.METRIC
        UnitPreference.IMPERIAL -> UnitSystem.IMPERIAL
        UnitPreference.AUTO -> if (deviceUsesImperial) UnitSystem.IMPERIAL else UnitSystem.METRIC
    }

    fun formatElevation(meters: Double, system: UnitSystem): String {
        if (!meters.isFinite()) return if (system == UnitSystem.IMPERIAL) "0 ft" else "0 m"
        return when (system) {
            UnitSystem.METRIC -> "${meters.roundToInt()} m"
            UnitSystem.IMPERIAL -> "${(meters * FEET_PER_METER).roundToInt()} ft"
        }
    }

    fun formatTrackDistance(meters: Double, system: UnitSystem, decimals: Int = 2): String {
        val safe = if (meters.isFinite() && meters > 0.0) meters else 0.0
        return when (system) {
            UnitSystem.METRIC -> "%.${decimals}f km".format(Locale.US, safe / 1000.0)
            UnitSystem.IMPERIAL -> "%.${decimals}f mi".format(Locale.US, safe / METERS_PER_MILE)
        }
    }

    fun formatShortDistance(meters: Double, system: UnitSystem): String {
        val safe = if (meters.isFinite() && meters > 0.0) meters else 0.0
        return when (system) {
            UnitSystem.METRIC -> if (safe < 1000.0) {
                "${safe.roundToInt()} m"
            } else {
                "${"%.1f".format(Locale.US, safe / 1000.0)} km"
            }
            UnitSystem.IMPERIAL -> {
                val feet = safe * FEET_PER_METER
                if (feet < 1000.0) {
                    "${feet.roundToInt()} ft"
                } else {
                    val miles = safe / METERS_PER_MILE
                    if (miles < 10.0) "${"%.1f".format(Locale.US, miles)} mi" else "${miles.roundToInt()} mi"
                }
            }
        }
    }

    fun formatNearbyDistance(meters: Double, system: UnitSystem): String {
        val safe = if (meters.isFinite() && meters > 0.0) meters else 0.0
        return when (system) {
            UnitSystem.METRIC -> "${(safe / 1000.0).roundToInt()} km"
            UnitSystem.IMPERIAL -> "${(safe / METERS_PER_MILE).roundToInt()} mi"
        }
    }

    fun formatOffRouteThreshold(thresholdMeters: Double, system: UnitSystem): String = when (system) {
        UnitSystem.METRIC -> "${thresholdMeters.roundToInt()} m"
        UnitSystem.IMPERIAL -> "${((thresholdMeters * FEET_PER_METER) / 10.0).roundToInt() * 10} ft"
    }

    /**
     * Picks the nearest round cartographic scale-bar step for [targetMeters], returning
     * `(stepLengthMeters, displayLabel)` so the bar width in dp remains true to scale.
     */
    fun pickScaleBarStep(targetMeters: Double, system: UnitSystem): Pair<Double, String> {
        val steps = if (system == UnitSystem.IMPERIAL) IMPERIAL_SCALE_STEPS else METRIC_SCALE_STEPS
        return steps.minByOrNull { abs(it.first - targetMeters) } ?: steps[3]
    }

    fun formatPreferenceLabel(preference: UnitPreference, resolved: UnitSystem): String = when (preference) {
        UnitPreference.AUTO -> "Auto (${if (resolved == UnitSystem.IMPERIAL) "mi, ft" else "km, m"})"
        UnitPreference.METRIC -> "Metric (km, m)"
        UnitPreference.IMPERIAL -> "Imperial (mi, ft)"
    }
}
