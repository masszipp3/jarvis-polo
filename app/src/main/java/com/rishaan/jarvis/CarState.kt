package com.rishaan.jarvis

import java.util.concurrent.ConcurrentHashMap

/** Latest readings from the car. Keys: rpm, speed, coolant, boost, battery, load, iat, rail, maf. */
class CarState {
    val values = ConcurrentHashMap<String, Double>()

    @Volatile
    var baro: Double? = null

    @Volatile
    var mil = false

    @Volatile
    var dtcCount = 0

    operator fun get(key: String): Double? = values[key]

    fun put(key: String, v: Double?) {
        if (v != null) values[key] = v
    }

    val running: Boolean
        get() = (values["rpm"] ?: 0.0) > 400.0

    fun clear() {
        values.clear()
        baro = null
        mil = false
        dtcCount = 0
    }
}
