package app.signalmap

import kotlin.math.floor

/** ~100 m grid. Positions are snapped to the south-west corner of a 0.001 x 0.001 degree cell. */
object Grid {
    const val STEP = 0.001

    fun snap(v: Double): Double = floor(v / STEP) * STEP

    /** Rounded to 3 decimals so it matches numeric(8,3) in the database exactly. */
    fun key(v: Double): String = String.format(java.util.Locale.US, "%.3f", snap(v))
}
