package com.example.agent

sealed interface Route {
    data class Macro(val name: String, val slotValues: Map<String, String>) : Route
    data class Goal(val text: String) : Route
}

object Router {

    private class Rule(
        val name: String,
        val regex: Regex,
        val extract: (MatchResult) -> Map<String, String>?,
    )

    private const val TIME_AFTER_ALARM =
        """\balarm\b(?:\s+(?:to|for|at))?\s+(\d{1,2})(?:(:|\s)(\d{2}))?\s*(?:(am|pm)\b)?(?!\d)"""

    private fun extractAlarmSlots(m: MatchResult): Map<String, String>? {
        val hour = m.groupValues[1]
        val sep = m.groupValues[2]
        val min = m.groupValues[3]
        val ampm = m.groupValues[4]
        if (sep.isEmpty() && min.isEmpty() && ampm.isEmpty()) return null
        val h = hour.toIntOrNull() ?: return null
        val mn = if (min.isEmpty()) 0 else (min.toIntOrNull() ?: return null)
        if (h !in 1..12 || mn !in 0..59) return null
        return mapOf(
            "hour" to h.toString(),
            "minute" to min.ifEmpty { "00" },
            "ampm" to ampm.ifEmpty { "AM" }.uppercase(),
        )
    }

    private const val TIMER_MINS = """(\d{1,3})\s*(?:min|mins|minute|minutes|m)\b"""

    private val rules = listOf(
        Rule(
            name = "start_timer",
            regex = Regex("""\b(?:start|play|resume)\b.*?$TIMER_MINS""", RegexOption.IGNORE_CASE),
            extract = { m ->
                val n = m.groupValues[1].toIntOrNull()?.takeIf { it in 1..999 } ?: return@Rule null
                mapOf("label" to "${n}m Timer")
            },
        ),
        Rule(
            name = "new_timer",
            regex = Regex("""\btimer\b.*?$TIMER_MINS""", RegexOption.IGNORE_CASE),
            extract = { m ->
                val n = m.groupValues[1].toIntOrNull()?.takeIf { it in 1..999 } ?: return@Rule null
                mapOf("minutes" to n.toString())
            },
        ),
        Rule(
            name = "edit_wakeup",
            regex = Regex("""\A(?=[\s\S]*\bwake[\s-]*up\b)[\s\S]*?$TIME_AFTER_ALARM""", RegexOption.IGNORE_CASE),
            extract = ::extractAlarmSlots,
        ),
        Rule(
            name = "new_alarm",
            regex = Regex(TIME_AFTER_ALARM, RegexOption.IGNORE_CASE),
            extract = ::extractAlarmSlots,
        ),
    )

    private val CLAUSE_SPLIT =
        Regex("""\s*(?:,|;|\r?\n|\.\s+|\bthen\b|\band\b)\s*""", RegexOption.IGNORE_CASE)
    private val LIST_NUM = Regex("""(?:^|\n)\s*\d+[.)]\s*""")

    fun route(input: String): Route {
        val trimmed = input.trim()
        for (rule in rules) {
            val match = rule.regex.find(trimmed) ?: continue
            val slots = rule.extract(match) ?: continue
            return Route.Macro(rule.name, slots)
        }
        return Route.Goal(trimmed)
    }

    fun routeAll(input: String): List<Route> {
        val raw = input.replace(LIST_NUM, "\n")
            .split(CLAUSE_SPLIT)
            .map { it.trim().trimEnd('.').trim() }
            .filter { it.isNotEmpty() }
            .map { route(it) }
        val merged = ArrayList<Route>()
        for (r in raw) {
            val prev = merged.lastOrNull()
            if (prev is Route.Goal && r is Route.Goal) {
                merged[merged.lastIndex] = Route.Goal("${prev.text}. ${r.text}")
            } else {
                merged += r
            }
        }
        return merged
    }
}
