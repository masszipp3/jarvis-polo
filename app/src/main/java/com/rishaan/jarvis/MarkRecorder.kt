package com.rishaan.jarvis

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs

/**
 * "MARK" recorder: keeps the last 2 minutes of live readings. When you mark a moment (for example
 * when the oil light flashes) it saves 60 s before and 30 s after, so we can see what the car was doing.
 *
 * addSample() / finishDue() run on the background thread; mark() can be called from anywhere.
 */
class MarkRecorder(private val file: File) {

    private class Sample(val t: Long, val values: Map<String, Double>)

    private class Field(val key: String, val label: String, val unit: String, val decimals: Int)

    private val fields = listOf(
        Field("rpm", "rpm", "", 0),
        Field("speed", "speed", "km/h", 0),
        Field("coolant", "coolant", "°C", 0),
        Field("oil", "oil", "°C", 0),
        Field("runtime", "engine on", "min", 1),
        Field("load", "load", "%", 0),
        Field("boost", "boost", "bar", 2),
        Field("battery", "battery", "V", 1),
        Field("rail", "fuel rail", "bar", 0),
        Field("egr", "EGR", "%", 0)
    )

    private val buffer = ArrayDeque<Sample>()
    private val pending = ConcurrentLinkedQueue<Long>()

    fun addSample(values: Map<String, Double>) {
        val now = System.currentTimeMillis()
        buffer.addLast(Sample(now, HashMap(values)))
        while (buffer.isNotEmpty() && now - buffer.first().t > 120_000) buffer.removeFirst()
    }

    fun mark() {
        pending.add(System.currentTimeMillis())
    }

    /** Saves every mark whose 30 s "after" window is complete. Returns the short summaries. */
    fun finishDue(): List<String> {
        val now = System.currentTimeMillis()
        val done = ArrayList<String>()
        while (true) {
            val m = pending.peek() ?: break
            if (now - m < 30_000) break
            pending.poll()
            done.add(save(m))
        }
        return done
    }

    /** Saves any unfinished marks with whatever data there is (called when disconnecting). */
    fun flush(): List<String> {
        val done = ArrayList<String>()
        while (true) {
            val m = pending.poll() ?: break
            done.add(save(m))
        }
        return done
    }

    fun count(): Int = readAll().lines().count { it.startsWith("=== MARK") }

    fun readAll(): String = try {
        if (file.exists()) file.readText() else ""
    } catch (e: Exception) {
        ""
    }

    /** The saved marks without the CSV rows, for reading on the phone. */
    fun readSummaries(): String = readAll().lines()
        .filter { !it.startsWith("CSV") && !Regex("^-?\\d").containsMatchIn(it) }
        .joinToString("\n")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    fun clear() {
        file.delete()
    }

    private fun save(markTime: Long): String {
        val window = buffer.filter { it.t in (markTime - 60_000)..(markTime + 30_000) }
        val number = count() + 1
        val stamp = SimpleDateFormat("d MMM yyyy HH:mm:ss", Locale.US).format(Date(markTime))
        val sb = StringBuilder()
        sb.append("=== MARK #$number — $stamp ===\n")
        if (window.isEmpty()) {
            sb.append("No live data was recorded around this mark.\n\n")
            appendToFile(sb.toString())
            return "Mark $number saved, but no live data was recorded."
        }

        val atMark = window.minByOrNull { abs(it.t - markTime) }!!
        sb.append("At the mark: ").append(describe(atMark.values)).append("\n")

        val before = window.filter { it.t <= markTime }
        if (before.size > 1) sb.append("Previous 60 s: ").append(ranges(before)).append("\n")
        val after = window.filter { it.t > markTime }
        if (after.size > 1) sb.append("Next 30 s: ").append(ranges(after)).append("\n")

        sb.append("CSV seconds_from_mark,").append(fields.joinToString(",") { it.key }).append("\n")
        for (s in window) {
            sb.append(String.format(Locale.US, "%.1f", (s.t - markTime) / 1000.0))
            for (f in fields) {
                sb.append(",")
                s.values[f.key]?.let { sb.append(String.format(Locale.US, "%.${f.decimals}f", it)) }
            }
            sb.append("\n")
        }
        sb.append("\n")
        appendToFile(sb.toString())

        val c = atMark.values["coolant"]
        val r = atMark.values["rpm"]
        return buildString {
            append("Mark $number saved.")
            if (c != null) append(" Coolant was ${c.toInt()} degrees")
            if (r != null) append(if (c != null) " at ${r.toInt()} RPM." else " Engine at ${r.toInt()} RPM.")
            else if (c != null) append(".")
        }
    }

    private fun appendToFile(text: String) {
        try {
            file.appendText(text)
        } catch (e: Exception) {
            // storage full or unavailable: nothing useful to do
        }
    }

    private fun fmt(v: Double, d: Int) = String.format(Locale.US, "%.${d}f", v)

    private fun describe(values: Map<String, Double>): String =
        fields.mapNotNull { f -> values[f.key]?.let { "${f.label} ${fmt(it, f.decimals)}${unit(f)}" } }
            .joinToString(" • ")

    private fun ranges(samples: List<Sample>): String =
        fields.mapNotNull { f ->
            val vs = samples.mapNotNull { it.values[f.key] }
            if (vs.isEmpty()) null
            else "${f.label} ${fmt(vs.min(), f.decimals)}–${fmt(vs.max(), f.decimals)}${unit(f)}"
        }.joinToString(" • ")

    private fun unit(f: Field) = if (f.unit.isEmpty()) "" else " ${f.unit}"
}
