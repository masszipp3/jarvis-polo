package com.rishaan.jarvis.obd

/** A standard OBD-II mode 01 reading: PID number, data bytes, display name/unit, and the conversion. */
class Pid(
    val pid: Int,
    val bytes: Int,
    val name: String = "",
    val unit: String = "",
    val decimals: Int = 0,
    val calc: (IntArray) -> Double
)

object Pids {
    private fun ab(b: IntArray) = b[0] * 256 + b[1]

    val LOAD = Pid(0x04, 1, "Engine load", "%") { it[0] * 100.0 / 255.0 }
    val COOLANT = Pid(0x05, 1, "Coolant temperature", "°C") { it[0] - 40.0 }
    val MAP = Pid(0x0B, 1, "Intake manifold pressure", "kPa") { it[0].toDouble() }
    val RPM = Pid(0x0C, 2, "Engine speed", "rpm") { ab(it) / 4.0 }
    val SPEED = Pid(0x0D, 1, "Road speed", "km/h") { it[0].toDouble() }
    val IAT = Pid(0x0F, 1, "Intake air temperature", "°C") { it[0] - 40.0 }
    val MAF = Pid(0x10, 2, "Air flow (MAF)", "g/s", 1) { ab(it) / 100.0 }
    val RUNTIME = Pid(0x1F, 2, "Engine running for", "min", 1) { ab(it) / 60.0 }
    val RAIL = Pid(0x23, 2, "Fuel rail pressure", "bar") { ab(it) * 10.0 / 100.0 }
    val EGR_CMD = Pid(0x2C, 1, "EGR commanded", "%") { it[0] * 100.0 / 255.0 }
    val BARO = Pid(0x33, 1, "Barometric pressure", "kPa") { it[0].toDouble() }
    val OIL = Pid(0x5C, 1, "Oil temperature", "°C") { it[0] - 40.0 }

    /** Everything shown on the ALL DATA screen (only the ones your car reports are read). */
    val ALL = listOf(
        LOAD, COOLANT, OIL, MAP, RPM, SPEED, IAT, MAF, RUNTIME, RAIL, EGR_CMD,
        Pid(0x11, 1, "Throttle position", "%") { it[0] * 100.0 / 255.0 },
        Pid(0x21, 2, "Distance with warning light on", "km") { ab(it).toDouble() },
        Pid(0x2D, 1, "EGR error", "%", 1) { it[0] * 100.0 / 128.0 - 100.0 },
        Pid(0x2F, 1, "Fuel level", "%") { it[0] * 100.0 / 255.0 },
        Pid(0x30, 1, "Warm-ups since codes cleared", "") { it[0].toDouble() },
        Pid(0x31, 2, "Distance since codes cleared", "km") { ab(it).toDouble() },
        BARO,
        Pid(0x42, 2, "Control module voltage", "V", 2) { ab(it) / 1000.0 },
        Pid(0x43, 2, "Absolute load", "%") { ab(it) * 100.0 / 255.0 },
        Pid(0x45, 1, "Relative throttle", "%") { it[0] * 100.0 / 255.0 },
        Pid(0x46, 1, "Outside air temperature", "°C") { it[0] - 40.0 },
        Pid(0x49, 1, "Accelerator pedal D", "%") { it[0] * 100.0 / 255.0 },
        Pid(0x4A, 1, "Accelerator pedal E", "%") { it[0] * 100.0 / 255.0 },
        Pid(0x4C, 1, "Throttle actuator commanded", "%") { it[0] * 100.0 / 255.0 },
        Pid(0x4D, 2, "Time run with warning light on", "min") { ab(it).toDouble() },
        Pid(0x4E, 2, "Time since codes cleared", "min") { ab(it).toDouble() },
        Pid(0x5E, 2, "Fuel rate", "L/h", 1) { ab(it) / 20.0 },
        Pid(0x61, 1, "Driver demand torque", "%") { it[0] - 125.0 },
        Pid(0x62, 1, "Actual engine torque", "%") { it[0] - 125.0 },
        Pid(0x63, 2, "Reference torque", "Nm") { ab(it).toDouble() }
    ).sortedBy { it.pid }
}
