package com.rishaan.jarvis.obd

import java.io.IOException
import java.util.Locale

/** Talks to an ELM327-compatible adapter (Vgate iCar Pro, iCar Pro 2S, vLinker...) using standard OBD-II. */
class Elm327(private val t: ObdTransport) {

    var version = ""
        private set
    var protocolCode = ""
        private set
    var isCan = true
        private set

    private val supported = HashSet<Int>()
    private val log = ArrayDeque<String>()
    private var logging = false

    /** Starts recording every command and reply (used to debug the VW module scan). */
    fun startLog() {
        log.clear()
        logging = true
        log.addLast("Adapter: $version  Protocol: ${protocolName()} ($protocolCode)")
    }

    /** Stops recording and returns the log text. */
    fun stopLog(): String {
        logging = false
        return log.joinToString("\n")
    }

    private fun record(line: String) {
        if (!logging) return
        log.addLast(line)
        while (log.size > 4000) log.removeFirst()
    }
    private var supportKnown = false
    private var timeouts = 0

    /** Sends one command and returns the cleaned reply (upper case, no spaces, one line per frame). "" on timeout. */
    fun send(cmd: String, timeoutMs: Long = 2500): String {
        t.clearInput()
        t.write(cmd + "\r")
        record("> $cmd")
        val raw = try {
            t.readUntilPrompt(timeoutMs).also { timeouts = 0 }
        } catch (e: ObdTimeoutException) {
            record("< (timeout) ${e.partial.trim()}")
            timeouts++
            if (timeouts >= 4) throw IOException("The adapter stopped responding")
            return ""
        }
        return clean(raw, cmd).also { record("< " + it.replace("\n", " | ")) }
    }

    private fun clean(raw: String, cmd: String): String {
        val echo = cmd.replace(" ", "").uppercase(Locale.ROOT)
        return raw.replace("SEARCHING...", "")
            .lines()
            .map { it.trim().replace(" ", "").uppercase(Locale.ROOT) }
            .filter { it.isNotEmpty() && it != echo }
            .joinToString("\n")
    }

    /**
     * Listens to the bus for [ms] milliseconds without sending anything (ELM "ATMA"),
     * using the current receive filter. Used when a VW module answers late.
     */
    fun monitor(ms: Long): String {
        t.clearInput()
        t.write("ATMA\r")
        val heard = try {
            t.readUntilPrompt(ms)
        } catch (e: ObdTimeoutException) {
            e.partial
        }
        t.write("\r") // any character stops monitoring
        try {
            t.readUntilPrompt(1500)
        } catch (e: ObdTimeoutException) {
            // fine
        }
        return clean(heard, "ATMA").lines().filter { it != "STOPPED" }.joinToString("\n")
            .also { record("> ATMA ${ms}ms\n< " + it.replace("\n", " | ")) }
    }

    /** Puts the adapter back into normal OBD-II mode after a VW module scan. */
    fun restoreObd() {
        send("ATD")
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1", "ATCAF1", "ATCRA")) send(c)
        send("ATSP" + protocolCode.ifEmpty { "0" })
        send("0100", 8000)
    }

    /** Resets the adapter and connects to the car. Ignition must be ON. */
    fun initialise() {
        send("ATZ", 5000)
        Thread.sleep(300)
        version = send("ATI").lines().firstOrNull { it.contains("ELM") || it.contains("V") } ?: "ELM327"
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1")) send(c)

        send("ATSP0") // automatic protocol search
        var r = send("0100", 12000)
        if (!hasData(r, "4100")) {
            // Polo GT TDI uses CAN 11-bit 500 kbaud: force it if the auto search failed
            send("ATSP6")
            r = send("0100", 8000)
        }
        if (!hasData(r, "4100")) {
            val why = if (r.contains("UNABLE") || r.contains("NODATA") || r.isEmpty())
                "The car isn't answering. Switch the ignition ON (or start the engine) and try again."
            else "Unexpected reply from the car: $r"
            throw IOException(why)
        }
        parseSupported(0x00, r)
        if (isSupported(0x20)) parseSupported(0x20, send("0120"))
        if (isSupported(0x40)) parseSupported(0x40, send("0140"))
        if (supportKnown && 0x60 in supported) parseSupported(0x60, send("0160"))

        val p = send("ATDPN").lines().firstOrNull() ?: ""
        protocolCode = if (p.length == 2 && p[0] == 'A') p.substring(1) else p
        isCan = protocolCode in setOf("6", "7", "8", "9")
    }

    fun protocolName(): String = when (protocolCode) {
        "1" -> "J1850 PWM"
        "2" -> "J1850 VPW"
        "3" -> "ISO 9141-2"
        "4" -> "KWP2000 slow"
        "5" -> "KWP2000 fast"
        "6" -> "CAN 11-bit 500k"
        "7" -> "CAN 29-bit 500k"
        "8" -> "CAN 11-bit 250k"
        "9" -> "CAN 29-bit 250k"
        else -> "OBD-II"
    }

    fun isSupported(pid: Int) = !supportKnown || pid in supported

    /** True once we know which PIDs the car reports. */
    val supportListKnown: Boolean get() = supportKnown

    /** Reads one live value, or null if the car doesn't report it. */
    fun query(p: Pid): Double? {
        if (!isSupported(p.pid)) return null
        val hex = String.format(Locale.US, "%02X", p.pid)
        val bytes = extract(send("01$hex"), "41$hex", p.bytes) ?: return null
        return try {
            p.calc(bytes)
        } catch (e: Exception) {
            null
        }
    }

    /** Check-engine light state and number of stored codes (PID 01 01). */
    fun readStatus(): Pair<Boolean, Int>? {
        val b = extract(send("0101"), "4101", 4) ?: return null
        return Pair((b[0] and 0x80) != 0, b[0] and 0x7F)
    }

    /** Battery voltage measured by the adapter at the OBD port. */
    fun batteryVoltage(): Double? {
        val r = send("ATRV")
        return Regex("""\d+(\.\d+)?""").find(r)?.value?.toDoubleOrNull()
    }

    fun readStoredDtcs(): List<String> = readCodes("03", "43")

    fun readPendingDtcs(): List<String> = readCodes("07", "47")

    private fun readCodes(mode: String, reply: String): List<String> {
        val r = send(mode, 6000)
        if (r.isEmpty() || r.contains("NODATA")) return emptyList()
        return Dtc.parse(r, isCan, reply)
    }

    /** Erases stored codes and turns off the check-engine light. Engine OFF, ignition ON. */
    fun clearDtcs(): Boolean = send("04", 6000).contains("44")

    private fun hasData(resp: String, prefix: String) = resp.lines().any { it.startsWith(prefix) }

    private fun parseSupported(base: Int, resp: String) {
        val hex = String.format(Locale.US, "%02X", base)
        val b = extract(resp, "41$hex", 4) ?: return
        supportKnown = true
        for (i in 0 until 32) {
            val bit = (b[i / 8] shr (7 - i % 8)) and 1
            if (bit == 1) supported.add(base + i + 1)
        }
    }

    private fun extract(resp: String, prefix: String, count: Int): IntArray? {
        if (resp.isEmpty()) return null
        for (line in resp.lines()) {
            if (line.startsWith(prefix) && line.length >= prefix.length + count * 2) {
                return try {
                    IntArray(count) { i ->
                        val s = prefix.length + i * 2
                        line.substring(s, s + 2).toInt(16)
                    }
                } catch (e: NumberFormatException) {
                    null
                }
            }
        }
        return null
    }
}
