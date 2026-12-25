package com.github.kr328.clash.design.util

import android.content.Context
import com.github.kr328.clash.common.compat.preferredLocale
import com.github.kr328.clash.core.model.Provider
import com.github.kr328.clash.design.R
import com.github.kr328.clash.service.model.Profile
import java.text.SimpleDateFormat
import java.util.*

private const val DATE_DATE_ONLY = "yyyy-MM-dd"
private const val DATE_TIME_ONLY = "HH:mm:ss.SSS"
private const val DATE_ALL = "$DATE_DATE_ONLY $DATE_TIME_ONLY"

fun Profile.Type.toString(context: Context): String {
    return when (this) {
        Profile.Type.File -> context.getString(R.string.file)
        Profile.Type.Url -> context.getString(R.string.url)
        Profile.Type.External -> context.getString(R.string.external)
    }
}

fun Provider.type(context: Context): String {
    val type = when (type) {
        Provider.Type.Proxy -> context.getString(R.string.proxy)
        Provider.Type.Rule -> context.getString(R.string.rule)
    }

    val vehicle = when (vehicleType) {
        Provider.VehicleType.HTTP -> context.getString(R.string.http)
        Provider.VehicleType.File -> context.getString(R.string.file)
        Provider.VehicleType.Inline -> context.getString(R.string.inline)
        Provider.VehicleType.Compatible -> context.getString(R.string.compatible)
    }

    return context.getString(R.string.format_provider_type, type, vehicle)
}

@JvmOverloads
fun Date.format(
    context: Context,
    includeDate: Boolean = true,
    includeTime: Boolean = true,
): String {
    val locale = context.resources.configuration.preferredLocale

    return when {
        includeDate && includeTime ->
            SimpleDateFormat(DATE_ALL, locale).format(this)
        includeDate ->
            SimpleDateFormat(DATE_DATE_ONLY, locale).format(this)
        includeTime ->
            SimpleDateFormat(DATE_TIME_ONLY, locale).format(this)
        else -> ""
    }
}

fun Long.toBytesString(): String {
    return when {
        this > 1024.0 * 1024 * 1024 * 1024 * 1024 * 1024 ->
            formatTwoDecimalsUnit(this.toDouble() / 1152921504606846976.0, "EiB")
        this > 1024.0 * 1024 * 1024 * 1024 * 1024 ->
            formatTwoDecimalsUnit(this.toDouble() / 1125899906842624.0, "PiB")
        this > 1024.0 * 1024 * 1024 * 1024 ->
            formatTwoDecimalsUnit(this.toDouble() / 1099511627776.0, "TiB")
        this > 1024 * 1024 * 1024 ->
            formatTwoDecimalsUnit(this.toDouble() / 1073741824.0, "GiB")
        this > 1024 * 1024 ->
            formatTwoDecimalsUnit(this.toDouble() / 1048576.0, "MiB")
        this > 1024 ->
            formatTwoDecimalsUnit(this.toDouble() / 1024.0, "KiB")
        else ->
            "$this Bytes"
    }
}

private fun formatTwoDecimalsUnit(value: Double, unit: String, suffix: String = ""): String {
    val scaled = kotlin.math.round(value * 100.0).toLong()
    val whole = scaled / 100L
    val frac = kotlin.math.abs((scaled % 100L).toInt())
    val sb = StringBuilder(20)
    if (scaled < 0L && whole == 0L) {
        sb.append('-')
    }
    sb.append(whole)
    sb.append('.')
    sb.append(('0'.code + frac / 10).toChar())
    sb.append(('0'.code + frac % 10).toChar())
    sb.append(' ')
    sb.append(unit)
    if (suffix.isNotEmpty()) {
        sb.append(suffix)
    }
    return sb.toString()
}

/** Format bytes per second as e.g. "123 KiB/s". */
fun Long.toSpeedString(): String {
    return when {
        this > 1024.0 * 1024 * 1024 * 1024 * 1024 * 1024 ->
            formatTwoDecimalsUnit(this.toDouble() / 1152921504606846976.0, "EiB", "/s")
        this > 1024.0 * 1024 * 1024 * 1024 * 1024 ->
            formatTwoDecimalsUnit(this.toDouble() / 1125899906842624.0, "PiB", "/s")
        this > 1024.0 * 1024 * 1024 * 1024 ->
            formatTwoDecimalsUnit(this.toDouble() / 1099511627776.0, "TiB", "/s")
        this > 1024 * 1024 * 1024 ->
            formatTwoDecimalsUnit(this.toDouble() / 1073741824.0, "GiB", "/s")
        this > 1024 * 1024 ->
            formatTwoDecimalsUnit(this.toDouble() / 1048576.0, "MiB", "/s")
        this > 1024 ->
            formatTwoDecimalsUnit(this.toDouble() / 1024.0, "KiB", "/s")
        else ->
            "$this Bytes/s"
    }
}

fun Double.toProgress(): Int {
    return this.toInt()
}

fun hasProfileTraffic(upload: Long, download: Long, total: Long): Boolean {
    return upload > 0L || download > 0L || total > 0L
}

fun formatProfileTraffic(upload: Long, download: Long, total: Long): String {
    val used = upload.coerceAtLeast(0L) + download.coerceAtLeast(0L)
    if (used <= 0L && total <= 0L) return ""
    return if (total > 0L) {
        "${used.toBytesString()} / ${total.toBytesString()}"
    } else {
        used.toBytesString()
    }
}

fun calculateProfileProgress(upload: Long, download: Long, total: Long, max: Int = 1000): Int {
    if (total <= 0L || max <= 0) return 0
    val used = upload.coerceAtLeast(0L) + download.coerceAtLeast(0L)
    val ratio = (used.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
    return kotlin.math.round(ratio * max).toInt()
}
private val dateStrFormatter = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
}

private val connectionStartFormatter = object : ThreadLocal<SimpleDateFormat>() {
    override fun initialValue(): SimpleDateFormat =
        SimpleDateFormat("HH:mm:ss", Locale.getDefault())
}

fun Long.toDateStr(): String {
    val formatter = dateStrFormatter.get()!!
    formatter.timeZone = TimeZone.getDefault()
    return formatter.format(Date(this))
}

/** Format connection start time (RFC3339) for display, e.g. "10:30:00". Returns "" if parse fails. */
fun String.formatConnectionStartTime(): String {
    val millis = parseRfc3339Millis(this) ?: return ""
    val formatter = connectionStartFormatter.get()!!
    formatter.timeZone = TimeZone.getDefault()
    return formatter.format(Date(millis))
}

private fun parseRfc3339Millis(value: String): Long? {
    val len = value.length
    if (len < 20) return null
    if (value[4] != '-' || value[7] != '-' ||
        (value[10] != 'T' && value[10] != 't') ||
        value[13] != ':' || value[16] != ':'
    ) {
        return null
    }

    val year = parseDigits(value, 0, 4) ?: return null
    val month = parseDigits(value, 5, 7) ?: return null
    val day = parseDigits(value, 8, 10) ?: return null
    val hour = parseDigits(value, 11, 13) ?: return null
    val minute = parseDigits(value, 14, 16) ?: return null
    val second = parseDigits(value, 17, 19) ?: return null

    var idx = 19
    var millis = 0
    if (idx < len && value[idx] == '.') {
        idx++
        val fracStart = idx
        var fracWeight = 100
        while (idx < len && value[idx] in '0'..'9') {
            if (fracWeight > 0) {
                millis += (value[idx] - '0') * fracWeight
                fracWeight /= 10
            }
            idx++
        }
        if (idx == fracStart) return null
    }

    val offsetMinutes = when {
        idx == len - 1 && (value[idx] == 'Z' || value[idx] == 'z') -> 0
        idx + 6 == len && (value[idx] == '+' || value[idx] == '-') && value[idx + 3] == ':' -> {
            val sign = if (value[idx] == '+') 1 else -1
            val offHour = parseDigits(value, idx + 1, idx + 3) ?: return null
            val offMin = parseDigits(value, idx + 4, idx + 6) ?: return null
            if (offHour > 23 || offMin > 59) return null
            sign * (offHour * 60 + offMin)
        }
        else -> return null
    }

    return try {
        val cal = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            isLenient = false
            clear()
            set(year, month - 1, day, hour, minute, second)
            set(Calendar.MILLISECOND, millis)
        }
        cal.timeInMillis - offsetMinutes * 60_000L
    } catch (_: Exception) {
        null
    }
}

private fun parseDigits(value: String, start: Int, end: Int): Int? {
    var acc = 0
    for (i in start until end) {
        val ch = value[i]
        if (ch !in '0'..'9') return null
        acc = acc * 10 + (ch - '0')
    }
    return acc
}