package com.example.agent

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class MacroStore(context: Context) {
    private val file = File(context.filesDir, "macros.json")
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    fun load(): List<Macro> {
        if (!file.exists()) return DEFAULTS.also { save(it) }
        val saved = try {
            json.decodeFromString<List<Macro>>(file.readText())
        } catch (e: Exception) {
            return DEFAULTS.also { save(it) }
        }
        val existing = saved.map { it.name }.toSet()
        val missing = DEFAULTS.filter { it.name !in existing }
        var changed = missing.isNotEmpty()
        val migrated = (saved + missing).map { m ->
            if (m.name == "edit_wakeup" && m.steps.any { it.value == "?Save" }) {
                changed = true
                m.copy(steps = m.steps.map { if (it.value == "?Save") it.copy(value = "Save") else it })
            } else m
        }
        return if (!changed) saved else migrated.also { save(it) }
    }

    fun save(macros: List<Macro>) = file.writeText(json.encodeToString(macros))

    companion object {
        private fun steps(vararg s: Pair<String, String>) = s.map { MacroStep(it.first, it.second) }
        private val SLOTS = listOf("hour", "minute", "ampm")

        val DEFAULTS = listOf(
            Macro(
                "edit_wakeup", SLOTS, steps(
                    "open" to "Clock", "tap" to "Alarm", "tap" to "FIRST_ALARM_TIME", "tap" to "TIME_INPUT_MODE",
                    "type" to "{hour}", "tap" to "Minute", "type" to "{minute}", "tap" to "{ampm}",
                    "tap" to "OK", "tap" to "Save",
                )
            ),
            Macro(
                "new_alarm", SLOTS, steps(
                    "open" to "Clock", "tap" to "?=Alarms", "tap" to "ADD_BUTTON", "wait" to "", "tap" to "TIME_INPUT_MODE",
                    "type" to "{hour}", "tap" to "Minute", "type" to "{minute}", "tap" to "{ampm}",
                    "tap" to "OK", "tap" to "?Save",
                )
            ),
            Macro(
                "new_timer", listOf("minutes"), steps(
                    "open" to "Clock", "tap" to "?=Timers", "tap" to "ADD_BUTTON",
                    "digits" to "{minutes}00", "tap" to "Start",
                )
            ),
            Macro(
                "start_timer", listOf("label"), steps(
                    "open" to "Clock", "tap" to "?=Timers", "tap_timer" to "{label}",
                )
            ),
        )
    }
}