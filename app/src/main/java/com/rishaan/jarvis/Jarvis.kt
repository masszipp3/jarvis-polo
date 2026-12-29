package com.rishaan.jarvis

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** Jarvis's voice: the phone's built-in text-to-speech, with a British accent if installed. */
class Jarvis(context: Context, private val listener: Listener) : TextToSpeech.OnInitListener {

    interface Listener {
        fun onSpeakingChanged(speaking: Boolean)
    }

    private val tts = TextToSpeech(context.applicationContext, this)
    private var ready = false
    private val pending = mutableListOf<String>()

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val r = tts.setLanguage(Locale.UK)
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            tts.setLanguage(Locale.US)
        }
        tts.setPitch(0.9f)
        tts.setSpeechRate(1.0f)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = listener.onSpeakingChanged(true)
            override fun onDone(utteranceId: String?) = listener.onSpeakingChanged(false)

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = listener.onSpeakingChanged(false)
        })
        ready = true
        pending.forEach { say(it, queue = true) }
        pending.clear()
    }

    /** Must be called on the main thread. */
    fun say(text: String, queue: Boolean = false) {
        if (text.isBlank()) return
        if (!ready) {
            pending.add(text)
            return
        }
        val mode = if (queue) TextToSpeech.QUEUE_ADD else TextToSpeech.QUEUE_FLUSH
        tts.speak(text, mode, null, "jarvis-${System.nanoTime()}")
    }

    fun shutdown() {
        tts.stop()
        tts.shutdown()
    }
}

enum class VoiceCommand { MARK, OIL, FULL_SCAN, STATUS, COOLANT, BATTERY, BOOST, RPM, SPEED, FAULTS, CLEAR, TIME, GREETING, HELP, UNKNOWN }

/** Turns what you said into a command, and builds Jarvis's spoken answers. */
object VoiceCommands {

    fun interpret(raw: String): VoiceCommand {
        val t = raw.lowercase(Locale.ROOT)
        fun has(vararg words: String) = words.any { t.contains(it) }
        return when {
            has("clear", "erase", "delete", "reset") && has("code", "fault", "error") -> VoiceCommand.CLEAR
            has("mark", "oil light", "oil warning", "record") -> VoiceCommand.MARK
            has("oil temp") -> VoiceCommand.OIL
            has("full scan", "full diagnos", "complete scan", "all module", "modules", "deep scan", "abs", "airbag", "air bag") -> VoiceCommand.FULL_SCAN
            has("fault", "error", "code", "problem", "issue", "diagnos", "scan", "check engine", "warning light") -> VoiceCommand.FAULTS
            has("temperature", "temp", "coolant", "overheat", "hot") -> VoiceCommand.COOLANT
            has("battery", "volt", "charging", "alternator") -> VoiceCommand.BATTERY
            has("boost", "turbo") -> VoiceCommand.BOOST
            has("rpm", "revs", "rev ") -> VoiceCommand.RPM
            has("speed", "how fast") -> VoiceCommand.SPEED
            has("status", "report", "health", "how is", "how's", "everything", "summary", "condition", "okay", "ok") -> VoiceCommand.STATUS
            has("time") -> VoiceCommand.TIME
            has("help", "what can you") -> VoiceCommand.HELP
            has("hello", "hey", "hi ", "good morning", "good evening", "jarvis", "you there") -> VoiceCommand.GREETING
            else -> VoiceCommand.UNKNOWN
        }
    }

    fun answer(cmd: VoiceCommand, s: CarState, owner: String): String = when (cmd) {
        VoiceCommand.COOLANT -> s["coolant"]?.let { v ->
            val n = v.roundToInt()
            "Engine coolant is $n degrees. " + when {
                v < 70 -> "Still warming up, so go easy on the throttle."
                v < 105 -> "That's perfectly normal."
                else -> "That's too hot. Pull over safely and switch off the engine."
            }
        } ?: "I can't read the engine temperature right now."

        VoiceCommand.BATTERY -> s["battery"]?.let { v ->
            val txt = fmt(v, 1)
            if (s.running) when {
                v < 13.0 -> "Charging voltage is low at $txt volts. The alternator may need checking."
                v > 15.0 -> "Charging voltage is high at $txt volts. Get the alternator checked."
                else -> "Charging at $txt volts. The alternator is healthy."
            } else when {
                v >= 12.4 -> "Battery is at $txt volts. Healthy."
                v >= 12.0 -> "Battery is at $txt volts. A little low; a good drive will top it up."
                else -> "Battery is low at $txt volts. The car may struggle to start."
            }
        } ?: "I can't read the battery voltage right now."

        VoiceCommand.BOOST -> s["boost"]?.let { "Turbo boost is ${fmt(it, 2)} bar." }
            ?: "Boost pressure isn't available yet."

        VoiceCommand.RPM -> s["rpm"]?.let { "Engine speed is ${it.roundToInt()} RPM." }
            ?: "I can't read the engine speed right now."

        VoiceCommand.SPEED -> s["speed"]?.let { "You're doing ${it.roundToInt()} kilometres per hour." }
            ?: "I can't read the road speed right now."

        VoiceCommand.OIL -> s["oil"]?.let { v ->
            "Oil temperature is ${v.roundToInt()} degrees. " + when {
                v < 70 -> "Still warming up."
                v < 120 -> "That's normal."
                else -> "That's very hot, so take it easy."
            }
        } ?: "Your engine doesn't report oil temperature through this connection."

        VoiceCommand.STATUS -> statusReport(s)

        VoiceCommand.TIME -> "It's ${SimpleDateFormat("h:mm a", Locale.US).format(Date())}."

        VoiceCommand.GREETING -> "At your service, $owner."

        VoiceCommand.HELP -> "Ask me for a status report, engine or oil temperature, battery, boost or speed. Say 'any faults' for an engine scan, 'full scan' to check every module, or 'mark' when a warning light comes on."

        VoiceCommand.UNKNOWN -> "Sorry, I didn't catch that. Try 'status report' or 'any faults'."

        VoiceCommand.FAULTS, VoiceCommand.CLEAR, VoiceCommand.FULL_SCAN, VoiceCommand.MARK -> ""
    }

    fun statusReport(s: CarState): String {
        val issues = mutableListOf<String>()
        s["coolant"]?.let { if (it >= 105) issues.add("the engine is running hot at ${it.roundToInt()} degrees") }
        s["battery"]?.let {
            if (s.running && it < 13.0) issues.add("charging voltage is low")
            if (s.running && it > 15.0) issues.add("charging voltage is too high")
            if (!s.running && it < 12.0) issues.add("the battery is low")
        }
        if (s.mil) issues.add("the check engine light is on with ${s.dtcCount} stored codes")

        val parts = mutableListOf<String>()
        s["coolant"]?.let { parts.add("coolant ${it.roundToInt()} degrees") }
        s["oil"]?.let { parts.add("oil ${it.roundToInt()} degrees") }
        s["battery"]?.let { parts.add("battery ${fmt(it, 1)} volts") }
        if (s.running) s["rpm"]?.let { parts.add("engine at ${it.roundToInt()} RPM") }
        val readings = if (parts.isEmpty()) "" else " " + parts.joinToString(", ").replaceFirstChar { it.uppercase() } + "."

        return if (issues.isEmpty()) "All systems nominal.$readings"
        else "Attention: ${issues.joinToString(", and ")}.$readings"
    }

    /** Speaks a code one character at a time so it's clear: "P 0 4 0 1". */
    fun spell(code: String) = code.toCharArray().joinToString(" ")

    fun fmt(v: Double, decimals: Int): String = String.format(Locale.US, "%.${decimals}f", v)
}
