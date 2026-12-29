package com.rishaan.jarvis.obd

/** A standard OBD-II mode 01 reading: PID number, how many data bytes it returns, and how to convert them. */
class Pid(val pid: Int, val bytes: Int, val calc: (IntArray) -> Double)

object Pids {
    val LOAD = Pid(0x04, 1) { it[0] * 100.0 / 255.0 }               // %
    val COOLANT = Pid(0x05, 1) { it[0] - 40.0 }                      // °C
    val MAP = Pid(0x0B, 1) { it[0].toDouble() }                      // kPa absolute
    val RPM = Pid(0x0C, 2) { (it[0] * 256 + it[1]) / 4.0 }           // rpm
    val SPEED = Pid(0x0D, 1) { it[0].toDouble() }                    // km/h
    val IAT = Pid(0x0F, 1) { it[0] - 40.0 }                          // °C
    val MAF = Pid(0x10, 2) { (it[0] * 256 + it[1]) / 100.0 }         // g/s
    val RAIL = Pid(0x23, 2) { (it[0] * 256 + it[1]) * 10.0 / 100.0 } // bar (diesel fuel rail)
    val BARO = Pid(0x33, 1) { it[0].toDouble() }                     // kPa
}
