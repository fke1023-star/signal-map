package app.signalmap

import android.content.Context

/** User settings, stored in SharedPreferences. */
object Settings {
    private const val PREFS = "settings"
    private const val KEY_PERIOD = "period_sec"
    private const val KEY_AUTOSTART = "auto_start"

    /** Measurement period choices, in seconds. */
    val PERIODS = intArrayOf(2, 5, 10, 30, 60, 300)
    const val DEFAULT_PERIOD = 5

    fun periodSec(ctx: Context): Int =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_PERIOD, DEFAULT_PERIOD)

    fun setPeriodSec(ctx: Context, sec: Int) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_PERIOD, sec).apply()

    fun autoStart(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTOSTART, false)

    fun setAutoStart(ctx: Context, on: Boolean) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTOSTART, on).apply()

    fun label(ctx: Context, sec: Int): String =
        if (sec < 60) ctx.getString(R.string.period_sec, sec)
        else ctx.getString(R.string.period_min, sec / 60)
}
