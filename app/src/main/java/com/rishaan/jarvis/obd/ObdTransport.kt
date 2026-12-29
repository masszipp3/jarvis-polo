package com.rishaan.jarvis.obd

import java.io.IOException

/** A link to the OBD adapter: classic Bluetooth (iCar Pro BT 3.0) or Bluetooth LE (iCar Pro 2S). */
interface ObdTransport {
    /** Blocks until connected. Throws IOException on failure. */
    fun connect()

    /** Sends raw text to the adapter (the caller adds the trailing '\r'). */
    fun write(data: String)

    /** Reads until the ELM327 '>' prompt. Throws [ObdTimeoutException] if it doesn't arrive in time. */
    fun readUntilPrompt(timeoutMs: Long): String

    /** Throws away anything still waiting to be read. */
    fun clearInput()

    fun close()
}

/** The adapter didn't answer in time. The link may still be fine. */
class ObdTimeoutException(val partial: String) : IOException("Adapter did not answer in time")
