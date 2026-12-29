package com.rishaan.jarvis.obd

import java.io.IOException
import java.util.Locale

/**
 * Deep scan of the Volkswagen control modules (the "hidden" ones: ABS, airbag, instruments...).
 *
 * The Polo 6R/6C (PQ25 platform, including the Indian Polo GT TDI) talks to most modules with
 * VW TP2.0 + KWP2000 over CAN. Some newer modules use UDS (ISO 15765). For each module we try
 * TP2.0 first, then UDS.
 *
 * This works on a standard ELM327 adapter, but TP2.0 is timing-sensitive, so it's "best effort":
 * a module that is slow to answer may need a second scan.
 */
class VwModule(
    val address: Int,          // VW address, e.g. 0x15 = airbag
    val name: String,
    val udsRequestId: Int?,    // UDS fallback request CAN ID
    val udsResponseId: Int?
) {
    val label: String get() = String.format(Locale.US, "%02X %s", address, name)
}

/** A problem with one module (it closed the channel, refused...). The scan moves on to the next module. */
class ModuleException(msg: String) : Exception(msg)

class ModuleFault(val code: String, val description: String, val detail: String)

class ModuleResult(
    val module: VwModule,
    val found: Boolean,
    val protocol: String = "",
    val partNumber: String = "",
    val faults: List<ModuleFault> = emptyList(),
    val error: String? = null
)

class VwScanner(private val elm: Elm327) {

    companion object {
        /** Modules a Polo GT TDI can have. Missing ones are simply reported as "not found". */
        val MODULES = listOf(
            VwModule(0x01, "Engine", 0x7E0, 0x7E8),
            VwModule(0x02, "Gearbox", 0x7E1, 0x7E9),
            VwModule(0x03, "ABS / ESP brakes", 0x713, 0x77D),
            VwModule(0x08, "Climate / AC", 0x746, 0x7B0),
            VwModule(0x09, "Central electronics", 0x70E, 0x778),
            VwModule(0x15, "Airbag", 0x715, 0x77F),
            VwModule(0x16, "Steering wheel", 0x70C, 0x776),
            VwModule(0x17, "Instruments", 0x714, 0x77E),
            VwModule(0x19, "CAN gateway", 0x710, 0x77A),
            VwModule(0x44, "Power steering", 0x712, 0x77C),
            VwModule(0x46, "Comfort system", null, null),
            VwModule(0x56, "Radio", 0x773, 0x7DD)
        )
    }

    /** Scans every module. [progress] is called before each one: (index, total, module). */
    fun scanAll(progress: (Int, Int, VwModule) -> Unit): List<ModuleResult> {
        val results = ArrayList<ModuleResult>()
        try {
            prepare()
            MODULES.forEachIndexed { i, m ->
                progress(i, MODULES.size, m)
                results.add(scanModule(m))
            }
        } finally {
            elm.restoreObd()
        }
        return results
    }

    /** Clears fault codes in the given modules. Returns the modules that accepted the clear. */
    fun clear(modules: List<ModuleResult>, progress: (VwModule) -> Unit): List<VwModule> {
        val cleared = ArrayList<VwModule>()
        try {
            prepare()
            for (r in modules) {
                progress(r.module)
                val ok = try {
                    when (r.protocol) {
                        "TP2.0" -> clearTp20(r.module)
                        "UDS" -> clearUds(r.module)
                        else -> false
                    }
                } catch (e: ModuleException) {
                    false
                }
                if (ok) cleared.add(r.module)
            }
        } finally {
            elm.restoreObd()
        }
        return cleared
    }

    private fun prepare() {
        if (!elm.isCan) throw ModuleException("The deep module scan needs a CAN-bus car, and this car didn't report CAN.")
        elm.send("ATSP6")
        elm.send("ATH0")
        elm.send("ATS0")
        elm.send("ATAT0")
    }

    private fun scanModule(m: VwModule): ModuleResult {
        // Bluetooth / adapter failures (IOException) end the whole scan; module problems just skip the module.
        try {
            scanTp20(m)?.let { return it }
        } catch (e: ModuleException) {
            // try UDS next
        }
        if (m.udsRequestId != null && m.udsResponseId != null) {
            try {
                scanUds(m)?.let { return it }
            } catch (e: ModuleException) {
                // not found
            }
        }
        return ModuleResult(m, found = false)
    }

    // ------------------------------------------------------------------ TP2.0 / KWP2000

    private fun scanTp20(m: VwModule): ModuleResult? {
        val ch = Tp20Channel(elm, m.address)
        if (!ch.open()) return null
        try {
            ch.request(intArrayOf(0x10, 0x89)) // VW diagnostic session (some modules refuse it; that's OK)

            val idReply = ch.request(intArrayOf(0x1A, 0x9B))
            val part = if (idReply != null && idReply.isNotEmpty() && idReply[0] == 0x5A) ascii(idReply.drop(2)) else ""

            val faults = ArrayList<ModuleFault>()
            var error: String? = null
            val r = ch.request(intArrayOf(0x18, 0x02, 0xFF, 0x00), 6000)
            when {
                r == null -> error = "No answer to the fault-code request. Try scanning again."
                r.isNotEmpty() && r[0] == 0x58 -> {
                    var i = 2
                    while (i + 2 < r.size) {
                        val code = (r[i] shl 8) or r[i + 1]
                        val status = r[i + 2]
                        if (code != 0xFFFF || status != 0) faults.add(VagCodes.fault(code, status))
                        i += 3
                    }
                }
                r.isNotEmpty() && r[0] == 0x7F -> error = "Module refused the request (code ${hex(r.getOrNull(2) ?: 0)})"
                else -> error = "Unexpected reply"
            }
            return ModuleResult(m, true, "TP2.0", part, faults, error)
        } finally {
            ch.close()
        }
    }

    private fun clearTp20(m: VwModule): Boolean {
        val ch = Tp20Channel(elm, m.address)
        if (!ch.open()) return false
        try {
            ch.request(intArrayOf(0x10, 0x89))
            val r = ch.request(intArrayOf(0x14, 0xFF, 0x00), 6000)
            return r != null && r.isNotEmpty() && r[0] == 0x54
        } finally {
            ch.close()
        }
    }

    // ------------------------------------------------------------------ UDS

    private fun setupUds(m: VwModule) {
        val req = m.udsRequestId ?: return
        val resp = m.udsResponseId ?: return
        elm.send("ATCAF1")
        elm.send("ATSTFF") // about 1 s: VW modules can be slow to answer
        elm.send(String.format(Locale.US, "ATSH%03X", req))
        elm.send(String.format(Locale.US, "ATCRA%03X", resp))
        elm.send(String.format(Locale.US, "ATFCSH%03X", req))
        elm.send("ATFCSD300000")
        elm.send("ATFCSM1")
    }

    /** "7F xx 78" = response pending: the module is busy and will answer shortly. */
    private fun isPending(line: String) =
        line.startsWith("7F") && line.length >= 6 && line.substring(4, 6) == "78"

    /**
     * Sends a UDS request. The adapter's timeout is about 1 s (ATSTFF) and it keeps listening after a
     * "response pending", so the real answer normally arrives in the same reply. If only "pending" came
     * back, ask again (fault-code reads are harmless to repeat).
     */
    private fun udsRequest(hexCmd: String, timeoutMs: Long = 8000): IntArray? {
        repeat(3) {
            val r = elm.send(hexCmd, timeoutMs)
            val lines = r.lines().filter { it.isNotEmpty() }
            val real = lines.filter { !isPending(it) }
            if (real.isNotEmpty() && real.none { it.contains("NODATA") }) return isoTpPayload(real.joinToString("\n"))
            if (lines.none { isPending(it) }) return null // nobody there
            Thread.sleep(400)
        }
        throw ModuleException("Module stayed busy (response pending). Try the scan again.")
    }

    private fun scanUds(m: VwModule): ModuleResult? {
        setupUds(m)
        val id = udsRequest("22F187") ?: return null
        if (id.isEmpty()) return null
        val part = if (id[0] == 0x62) ascii(id.drop(3)) else ""

        val faults = ArrayList<ModuleFault>()
        var error: String? = null
        val r = try {
            udsRequest("19020D") // confirmed + pending + failing now
        } catch (e: ModuleException) {
            return ModuleResult(m, true, "UDS", part, emptyList(), e.message)
        }
        when {
            r == null -> error = "No answer to the fault-code request. Try scanning again."
            r.isNotEmpty() && r[0] == 0x59 -> {
                var i = 3
                while (i + 3 < r.size) {
                    val sae = Dtc.decode(String.format(Locale.US, "%02X%02X", r[i], r[i + 1]))
                    val ftb = r[i + 2]
                    val status = r[i + 3]
                    if (sae != null) {
                        val state = when {
                            (status and 0x08) != 0 -> "stored"
                            (status and 0x04) != 0 -> "pending"
                            else -> "active"
                        }
                        faults.add(
                            ModuleFault(
                                "$sae-${hex(ftb)}",
                                Dtc.describe(sae),
                                "$state, status ${hex(status)}"
                            )
                        )
                    }
                    i += 4
                }
            }
            r.isNotEmpty() && r[0] == 0x7F -> error = "Module refused the request (code ${hex(r.getOrNull(2) ?: 0)})"
            else -> error = "Unexpected reply"
        }
        return ModuleResult(m, true, "UDS", part, faults, error)
    }

    private fun clearUds(m: VwModule): Boolean {
        setupUds(m)
        val r = udsRequest("14FFFFFF")
        return r != null && r.isNotEmpty() && r[0] == 0x54
    }

    // ------------------------------------------------------------------ helpers

    private fun isoTpPayload(resp: String): IntArray? {
        val lines = resp.lines().filter { it.isNotEmpty() }
        if (lines.isEmpty() || lines.any { it.contains("NODATA") || it.contains("ERROR") || it == "?" }) return null
        val frame = Regex("^([0-9A-F]):([0-9A-F]*)$")
        val joined: String = if (lines.any { frame.matches(it) }) {
            var len = -1
            val sb = StringBuilder()
            for (l in lines) {
                if (Regex("^[0-9A-F]{3}$").matches(l)) {
                    len = l.toInt(16)
                    continue
                }
                frame.find(l)?.let { sb.append(it.groupValues[2]) }
            }
            if (len > 0 && sb.length > len * 2) sb.substring(0, len * 2) else sb.toString()
        } else {
            lines.firstOrNull { Regex("^[0-9A-F]+$").matches(it) } ?: return null
        }
        if (joined.length < 2 || joined.length % 2 != 0) return null
        return IntArray(joined.length / 2) { joined.substring(it * 2, it * 2 + 2).toInt(16) }
    }

    private fun ascii(bytes: List<Int>): String =
        bytes.map { if (it in 0x20..0x7E) it.toChar() else ' ' }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(40)

    private fun hex(v: Int) = String.format(Locale.US, "%02X", v)
}

/**
 * VW TP2.0 channel over an ELM327.
 * Setup:   tester -> 0x200: [addr C0 00 10 00 03 01]   module -> 0x200+addr: [00 D0 rxLo rxHi txLo txHi 01]
 * Params:  tester: A0 0F 8A FF 32 FF                    module: A1 0F 8A FF 4A FF
 * Data:    first byte = opcode (high nibble) + sequence (low nibble); first packet carries a 2-byte length.
 *          0x0 / 0x1 = waits for ACK (more / last), 0x2 / 0x3 = no ACK (more / last), 0xB = ACK.
 */
class Tp20Channel(private val elm: Elm327, private val dest: Int) {

    private var txSeq = 0
    private var rxSeq = 0
    private var lastSend = 0L

    fun open(): Boolean {
        elm.send("ATCAF0")
        elm.send("ATST10") // 64 ms: keeps our ACKs fast enough for TP2.0
        elm.send("ATSH200")
        elm.send(String.format(Locale.US, "ATCRA%03X", 0x200 + dest))
        val r = send(String.format(Locale.US, "%02XC00010000301", dest))
        val b = frames(r).firstOrNull { it.size >= 7 && it[1] == 0xD0 } ?: return false
        val moduleRx = ((b[3] and 0x07) shl 8) or b[2] // the ID we transmit on
        val moduleTx = ((b[5] and 0x07) shl 8) or b[4] // the ID the module transmits on
        elm.send(String.format(Locale.US, "ATSH%03X", moduleRx))
        elm.send(String.format(Locale.US, "ATCRA%03X", moduleTx))
        val p = send("A00F8AFF32FF")
        return frames(p).any { it.isNotEmpty() && it[0] == 0xA1 }
    }

    fun close() {
        send("A8")
    }

    /** Sends a short KWP2000 request (up to 5 bytes) and returns the module's KWP reply, or null. */
    fun request(payload: IntArray, timeoutMs: Long = 4000): IntArray? {
        if (System.currentTimeMillis() - lastSend > 600) send("A3") // keep the channel alive

        val frame = IntArray(3 + payload.size)
        frame[0] = 0x10 or txSeq
        frame[1] = 0x00
        frame[2] = payload.size
        payload.copyInto(frame, 3)
        txSeq = (txSeq + 1) and 0xF

        var reply = send(frame.joinToString("") { String.format(Locale.US, "%02X", it) })
        val msg = ArrayList<Int>()
        val deadline = System.currentTimeMillis() + timeoutMs

        while (System.currentTimeMillis() < deadline) {
            var complete = false
            var needAck = false
            for (f in frames(reply)) {
                val op = f[0] shr 4
                val seq = f[0] and 0xF
                when (op) {
                    0x0, 0x1, 0x2, 0x3 -> {
                        val waitsForAck = op == 0x0 || op == 0x1
                        if (seq != rxSeq) {
                            // a repeat of a frame we already have (we were too slow to ACK)
                            if (waitsForAck) needAck = true
                            continue
                        }
                        for (i in 1 until f.size) msg.add(f[i])
                        rxSeq = (rxSeq + 1) and 0xF
                        if (waitsForAck) needAck = true
                        if (op == 0x1 || op == 0x3) complete = true
                    }
                    0xA -> if (f[0] == 0xA8) throw ModuleException("Module closed the channel")
                    else -> Unit // 0xB / 0x9 = the module ACKing us
                }
            }

            if (complete) {
                val out = payloadOf(msg)
                val pending = out != null && out.size >= 3 && out[0] == 0x7F && out[2] == 0x78
                if (!pending) {
                    if (needAck) send(ack())
                    return out
                }
                // "response pending": ACK it and keep listening for the real answer
                msg.clear()
                reply = if (needAck) send(ack()) else ""
                if (frames(reply).isEmpty()) reply = elm.monitor(1500)
                continue
            }

            reply = if (needAck) send(ack()) else ""
            if (frames(reply).isEmpty()) reply = elm.monitor(500)
            if (frames(reply).isEmpty()) break
        }
        return null
    }

    private fun send(hexCmd: String): String {
        lastSend = System.currentTimeMillis()
        return elm.send(hexCmd, 2000)
    }

    private fun ack() = String.format(Locale.US, "B%X", rxSeq)

    private fun payloadOf(msg: List<Int>): IntArray? {
        if (msg.size < 2) return null
        val len = ((msg[0] and 0x0F) shl 8) or msg[1]
        val end = minOf(2 + len, msg.size)
        return msg.subList(2, end).toIntArray()
    }

    private fun frames(resp: String): List<IntArray> {
        val hexLine = Regex("^[0-9A-F]+$")
        return resp.lines()
            .filter { it.length >= 2 && it.length % 2 == 0 && hexLine.matches(it) }
            .map { l -> IntArray(l.length / 2) { l.substring(it * 2, it * 2 + 2).toInt(16) } }
    }
}

/** VW's own 5-digit fault codes (KWP2000 modules). */
object VagCodes {

    fun fault(code: Int, status: Int): ModuleFault {
        val num = String.format(Locale.US, "%05d", code)
        val pCode = toPCode(code)
        val display = if (pCode != null) "$num / $pCode" else num
        val description = MEANINGS[code]
            ?: pCode?.let { Dtc.describe(it) }
            ?: "VW fault code $num"
        return ModuleFault(display, description, "status ${String.format(Locale.US, "%02X", status)}")
    }

    /** VW codes 16384 and up are OBD P-codes: 16486 = P0102, 17965 = P1557. */
    fun toPCode(code: Int): String? {
        if (code < 0x4000 || code >= 0x4000 + 4096) return null
        val d = code - 0x4000
        return String.format(Locale.US, "P%d%03d", d / 1024, d % 1024)
    }

    private val MEANINGS = mapOf(
        283 to "ABS wheel speed sensor, front left",
        285 to "ABS wheel speed sensor, front right",
        287 to "ABS wheel speed sensor, rear right",
        290 to "ABS wheel speed sensor, rear left",
        532 to "Supply voltage (B+) out of range",
        588 to "Airbag igniter, driver side",
        589 to "Airbag igniter, passenger side",
        595 to "Crash data stored (airbag module)",
        625 to "Vehicle speed signal",
        668 to "Supply voltage, terminal 30",
        1044 to "Control module incorrectly coded",
        1217 to "Side airbag igniter, driver side",
        1218 to "Side airbag igniter, passenger side",
        1299 to "Diagnostic interface for data bus",
        1312 to "Powertrain data bus fault",
        1314 to "No communication with the engine module",
        1316 to "No communication with the ABS module",
        1317 to "No communication with the instrument cluster",
        1321 to "No communication with the airbag module",
        65535 to "Control module internal fault"
    )
}
