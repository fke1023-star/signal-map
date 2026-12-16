package app.signalmap

import android.graphics.Color

/** What the map is coloured by. */
enum class Metric { COVERAGE, QUALITY, SPEED }

/** Five-step green -> red scale. Thresholds follow common LTE/NR drive-test practice. */
object SignalColors {
    // Excellent, good, fair, poor, bad
    val palette = intArrayOf(
        Color.rgb(0x1a, 0x98, 0x50),
        Color.rgb(0x91, 0xcf, 0x60),
        Color.rgb(0xfe, 0xe0, 0x8b),
        Color.rgb(0xfc, 0x8d, 0x59),
        Color.rgb(0xd7, 0x30, 0x27)
    )

    /** RSRP (dBm): >= -80 / -90 / -100 / -110 / below */
    val rsrpSteps = intArrayOf(-80, -90, -100, -110)
    val rsrpLabels = arrayOf("≥ -80", "-80…-90", "-90…-100", "-100…-110", "< -110")

    /** SINR (dB): >= 20 / 13 / 5 / 0 / below */
    val sinrSteps = intArrayOf(20, 13, 5, 0)
    val sinrLabels = arrayOf("≥ 20", "13…20", "5…13", "0…5", "< 0")

    /** Download Mbps: >= 100 / 50 / 20 / 5 / below */
    val speedSteps = intArrayOf(100, 50, 20, 5)
    val speedLabels = arrayOf("≥ 100", "50…100", "20…50", "5…20", "< 5")

    fun speedColor(mbps: Double) = palette[level(mbps.toInt(), speedSteps)]

    fun level(value: Int, steps: IntArray): Int {
        steps.forEachIndexed { i, t -> if (value >= t) return i }
        return steps.size
    }

    fun colorFor(stat: GridStat, metric: Metric): Int? = when (metric) {
        Metric.COVERAGE -> palette[level(stat.avgRsrp, rsrpSteps)]
        Metric.QUALITY -> stat.avgSinr?.let { palette[level(it, sinrSteps)] }
        Metric.SPEED -> null
    }

    /** Same colour with alpha (0-255). */
    fun withAlpha(c: Int, a: Int) = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))
}
