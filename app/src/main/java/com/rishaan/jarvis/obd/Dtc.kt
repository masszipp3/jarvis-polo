package com.rishaan.jarvis.obd

import java.util.Locale

/** Decodes OBD-II fault codes (mode 03 stored / mode 07 pending) and gives plain-English meanings. */
object Dtc {

    private val frameLine = Regex("^([0-9A-F]):(.*)$")
    private val lengthLine = Regex("^[0-9A-F]{3}$")

    /**
     * @param resp cleaned adapter reply (spaces removed, upper case, one line per frame)
     * @param isCan CAN replies carry a "number of codes" byte after the mode byte
     * @param modeByte "43" for stored codes, "47" for pending codes
     */
    fun parse(resp: String, isCan: Boolean, modeByte: String): List<String> {
        val lines = resp.lines().map { it.replace(" ", "").trim() }.filter { it.isNotEmpty() }
        val chunks = mutableListOf<String>()

        if (lines.any { frameLine.matches(it) }) {
            // Multi-frame CAN reply: "00A", "0:43040101...", "1:..."
            val sb = StringBuilder()
            var byteLength = -1
            for (l in lines) {
                if (lengthLine.matches(l)) {
                    byteLength = l.toIntOrNull(16) ?: -1
                    continue
                }
                frameLine.find(l)?.let { sb.append(it.groupValues[2]) }
            }
            var joined = sb.toString()
            if (byteLength > 0 && joined.length > byteLength * 2) joined = joined.substring(0, byteLength * 2)
            chunks.add(joined)
        } else {
            chunks.addAll(lines)
        }

        val codes = LinkedHashSet<String>()
        for (c in chunks) {
            if (!c.startsWith(modeByte)) continue
            var data = c.substring(2)
            if (isCan && data.length >= 2) data = data.substring(2)
            var i = 0
            while (i + 4 <= data.length) {
                decode(data.substring(i, i + 4))?.let { codes.add(it) }
                i += 4
            }
        }
        return codes.toList()
    }

    /** Decodes a 2-byte SAE code ("0401" -> "P0401"). */
    fun decode(hex: String): String? {
        val b1 = hex.substring(0, 2).toIntOrNull(16) ?: return null
        val b2 = hex.substring(2, 4).toIntOrNull(16) ?: return null
        if (b1 == 0 && b2 == 0) return null
        val letter = "PCBU"[b1 shr 6]
        val d1 = (b1 shr 4) and 0x3
        val d2 = b1 and 0xF
        return String.format(Locale.US, "%c%d%X%02X", letter, d1, d2, b2)
    }

    fun describe(code: String): String {
        MEANINGS[code]?.let { return it }
        return when {
            code.startsWith("P1") || code.startsWith("P3") -> "Volkswagen-specific engine code"
            code.startsWith("P") -> "Engine / powertrain fault"
            code.startsWith("C") -> "Chassis fault (brakes, ABS, steering)"
            code.startsWith("B") -> "Body fault (airbag, lights, comfort)"
            code.startsWith("U") -> "Network / module communication fault"
            else -> "Unknown fault"
        }
    }

    /** Common codes on the 1.5 / 1.6 TDI common-rail diesel, plus general ones. */
    private val MEANINGS = mapOf(
        "P0016" to "Crankshaft / camshaft position correlation",
        "P0045" to "Turbo boost control circuit open",
        "P0046" to "Turbo boost control circuit range / performance",
        "P0047" to "Turbo boost control circuit low",
        "P0048" to "Turbo boost control circuit high",
        "P0069" to "Manifold pressure and barometric pressure don't agree",
        "P0087" to "Fuel rail pressure too low",
        "P0088" to "Fuel rail pressure too high",
        "P0089" to "Fuel pressure regulator performance",
        "P0100" to "Mass air flow sensor circuit",
        "P0101" to "Mass air flow sensor range / performance",
        "P0102" to "Mass air flow sensor circuit low",
        "P0103" to "Mass air flow sensor circuit high",
        "P0105" to "Manifold pressure sensor circuit",
        "P0106" to "Manifold pressure sensor range / performance",
        "P0112" to "Intake air temperature sensor low",
        "P0113" to "Intake air temperature sensor high",
        "P0115" to "Coolant temperature sensor circuit",
        "P0116" to "Coolant temperature sensor range / performance",
        "P0117" to "Coolant temperature sensor low",
        "P0118" to "Coolant temperature sensor high",
        "P0128" to "Engine not warming up enough (thermostat may be stuck open)",
        "P0190" to "Fuel rail pressure sensor circuit",
        "P0191" to "Fuel rail pressure sensor range / performance",
        "P0200" to "Injector circuit fault",
        "P0201" to "Injector circuit, cylinder 1",
        "P0202" to "Injector circuit, cylinder 2",
        "P0203" to "Injector circuit, cylinder 3",
        "P0204" to "Injector circuit, cylinder 4",
        "P0234" to "Turbo overboost",
        "P0236" to "Boost pressure sensor range / performance",
        "P0237" to "Boost pressure sensor circuit low",
        "P0238" to "Boost pressure sensor circuit high",
        "P0299" to "Turbo underboost (not enough boost)",
        "P0300" to "Random or multiple cylinder misfire",
        "P0301" to "Misfire, cylinder 1",
        "P0302" to "Misfire, cylinder 2",
        "P0303" to "Misfire, cylinder 3",
        "P0304" to "Misfire, cylinder 4",
        "P0335" to "Crankshaft position sensor circuit",
        "P0340" to "Camshaft position sensor circuit",
        "P0341" to "Camshaft position sensor range / performance",
        "P0380" to "Glow plug circuit",
        "P0400" to "EGR flow fault",
        "P0401" to "EGR flow insufficient",
        "P0402" to "EGR flow excessive",
        "P0403" to "EGR valve control circuit",
        "P0404" to "EGR valve range / performance",
        "P0405" to "EGR position sensor low",
        "P0406" to "EGR position sensor high",
        "P0420" to "Catalytic converter efficiency below threshold",
        "P0480" to "Cooling fan control circuit",
        "P0500" to "Vehicle speed sensor",
        "P0504" to "Brake light switch signals don't agree",
        "P0545" to "Exhaust gas temperature sensor circuit low",
        "P0546" to "Exhaust gas temperature sensor circuit high",
        "P0562" to "System voltage low",
        "P0563" to "System voltage high",
        "P0571" to "Brake light switch circuit",
        "P0600" to "Engine computer communication fault",
        "P0606" to "Engine computer internal fault",
        "P0627" to "Fuel pump control circuit open",
        "P0638" to "Intake throttle / flap range / performance",
        "P0670" to "Glow plug control module circuit",
        "P0671" to "Glow plug, cylinder 1",
        "P0672" to "Glow plug, cylinder 2",
        "P0673" to "Glow plug, cylinder 3",
        "P0674" to "Glow plug, cylinder 4",
        "P0700" to "Gearbox control fault reported",
        "P2002" to "Diesel particulate filter efficiency below threshold",
        "P2015" to "Intake manifold flap position sensor range / performance",
        "P242F" to "Diesel particulate filter ash build-up",
        "P2452" to "Diesel particulate filter pressure sensor circuit",
        "P2453" to "Diesel particulate filter pressure sensor range / performance",
        "P2463" to "Diesel particulate filter soot build-up",
        "U0100" to "Lost communication with the engine computer",
        "U0101" to "Lost communication with the gearbox computer",
        "U0121" to "Lost communication with the ABS module",
        "U0140" to "Lost communication with the body control module",
        "U0151" to "Lost communication with the airbag module",
        "U0155" to "Lost communication with the instrument cluster"
    )
}
