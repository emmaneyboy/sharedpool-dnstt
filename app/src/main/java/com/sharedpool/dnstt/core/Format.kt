package com.sharedpool.dnstt.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

fun Throwable.messageOr(): String =
    message?.takeIf { it.isNotBlank() } ?: this::class.java.simpleName

fun formatBytes(bytes: Long): String {
    val v = bytes.coerceAtLeast(0L).toDouble()
    if (v < 1024.0) return "${bytes.coerceAtLeast(0L)} B"
    val units = arrayOf("KiB", "MiB", "GiB", "TiB")
    var value = v / 1024.0
    var idx = 0
    while (value >= 1024.0 && idx < units.lastIndex) {
        value /= 1024.0
        idx++
    }
    return String.format(Locale.US, "%.2f %s", value, units[idx])
}

fun formatBps(bytesPerSecond: Double): String {
    val v = abs(bytesPerSecond)
    if (v < 1024.0) return String.format(Locale.US, "%.0f B/s", v)
    val kib = v / 1024.0
    if (kib < 1024.0) return String.format(Locale.US, "%.1f KiB/s", kib)
    return String.format(Locale.US, "%.2f MiB/s", kib / 1024.0)
}

/** Notification-friendly rate using bits per second (matches carrier speed tests). */
fun formatBitsPerSecond(bytesPerSecond: Double): String {
    val bits = abs(bytesPerSecond) * 8.0
    return when {
        bits < 1_000.0 -> String.format(Locale.US, "%.0f bps", bits)
        bits < 1_000_000.0 -> String.format(Locale.US, "%.1f kbps", bits / 1_000.0)
        else -> String.format(Locale.US, "%.2f Mbps", bits / 1_000_000.0)
    }
}

fun formatDuration(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%02d:%02d", m, s)
}

fun formatClock(ms: Long): String {
    val sec = (ms.coerceAtLeast(0L) / 1000L)
    return if (sec >= 60) String.format(Locale.US, "%dm %02ds", sec / 60, sec % 60) else "${sec}s"
}

fun formatTime(ms: Long): String {
    if (ms <= 0L) return "—"
    return SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ms))
}

fun formatRtt(ms: Double): String = when {
    ms <= 0.0 -> "—"
    ms >= 1000.0 -> String.format(Locale.US, "%.2f s", ms / 1000.0)
    else -> String.format(Locale.US, "%.0f ms", ms)
}

fun formatScore(score: Double): String = when {
    score <= 0.0 -> "—"
    score.isNaN() || score.isInfinite() -> "—"
    else -> String.format(Locale.US, "%.1f", score)
}
