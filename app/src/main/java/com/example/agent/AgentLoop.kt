package com.example.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

private const val SCHEMA =
    """{"action":"tap|panel|quick_tile|type|open|scroll|back|home|wait|ask_user|done","value":"","reason":""}"""

class AgentLoop(private val providerFor: (String) -> LlmProvider) {

    companion object {
        private val MODELS = listOf("gemini-3.5-flash-lite", "gemini-flash-latest")
        private const val MAX_VISION_CALLS = 5
    }

    private data class VisionDecision(val action: String, val x: Int, val y: Int, val reason: String)

    private fun parseVisionDecision(raw: String): VisionDecision? {
        val cleaned = raw.trim()
            .removePrefix("```json").removePrefix("```")
            .removeSuffix("```").trim()
        return try {
            val obj = JSONObject(cleaned)
            val act = obj.optString("action", "")
            val reason = obj.optString("reason", "")
            when (act) {
                "tap_xy" -> {
                    val x = obj.optInt("x", -1)
                    val y = obj.optInt("y", -1)
                    if (x in 0..1000 && y in 0..1000) VisionDecision(act, x, y, reason) else null
                }
                "done" -> VisionDecision("done", -1, -1, reason)
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun normLabel(s: String): String =
        s.trim().lowercase()
            .removeSuffix("=on").removeSuffix("=off").trim()
            .removeSuffix("[on]").removeSuffix("[off]").trim()
            .removeSuffix("(switch)").trim()
            .replace('\u2010', '-').replace('\u2011', '-')
            .replace('\u2012', '-').replace('\u2013', '-').replace('\u2212', '-')

    private fun isTargetInLabels(target: String, labels: String): Boolean {
        val t = normLabel(target.removePrefix("="))
        if (t.isEmpty()) return false
        if (t in setOf("add_button", "first_alarm_time", "time_input_mode")) return true
        return labels.split(" | ").any { entry ->
            val e = normLabel(entry)
            e.isNotEmpty() && (e == t || e.contains(t))
        }
    }

    private fun postPanelCompletion(goal: String): Pair<Boolean, Boolean> {
        val clauses = goal.split(". ")
            .map { normLabel(it.replace("\"", "").replace("'", "")) }
            .filter { it.isNotEmpty() }
        val wifiIdx = clauses.indexOfLast { it.contains("wi-fi") || it.replace("-", "").contains("wifi") }
        if (wifiIdx < 0) return false to false
        val remaining = clauses.drop(wifiIdx + 1)
        fun isDone(c: String) = c == "done" || c == "say done"
        fun isHome(c: String) = c == "home" ||
            (c.contains("home") && Regex("""\b(go|come|back|return)\b""").containsMatchIn(c))
        if (!remaining.all { isDone(it) || isHome(it) }) return false to false
        return true to remaining.any { isHome(it) }
    }

    suspend fun run(
        goal: String,
        maxSteps: Int = 25,
        onLog: (String) -> Unit,
        confirm: suspend (String) -> Boolean,
    ): Boolean {
        val history = ArrayList<String>()
        var lastHash = 0
        var lastFailed = false
        var failStreak = 0
        var lastAction = ""
        var lastTapXy: Pair<Int, Int>? = null
        var lastSwitchLog = ""
        var visionCalls = 0
        var preScrollHash: Int? = null
        var deadScrollStreak = 0
        try {
            for (step in 1..maxSteps) {
                coroutineContext.ensureActive()
                val svc = AgentService.instance
                if (svc == null) {
                    onLog("Accessibility service not enabled."); return false
                }
                val screen = svc.dumpScreen()
                val hash = screen.hashCode()
                if (preScrollHash != null) {
                    if (hash == preScrollHash) {
                        deadScrollStreak++
                        if (deadScrollStreak >= 2) {
                            onLog("Stopped: scroll had no effect twice")
                            return false
                        }
                    } else {
                        deadScrollStreak = 0
                    }
                    preScrollHash = null
                }
                val unchanged = step > 1 && hash == lastHash
                lastHash = hash
                if (unchanged && lastFailed) {
                    onLog("Screen unchanged, retrying with scroll")
                    preScrollHash = hash
                    svc.scroll("down", onLog)
                    history += "scroll:down (auto)"
                    lastAction = ""
                    lastTapXy = null
                    lastFailed = false
                    delay(1500); continue
                }
                val labels = svc.clickableLabels(onLog)
                val switchesNow = labels.split(" | ")
                    .filter { it.endsWith("[on]") || it.endsWith("[off]") }
                    .joinToString(" | ")
                if (switchesNow.isNotEmpty() && switchesNow != lastSwitchLog) {
                    onLog("Switches: $switchesNow")
                    lastSwitchLog = switchesNow
                }
                val raw = ask(buildPrompt(goal, screen, labels, history.takeLast(8)), onLog)
                    ?: return false
                val a = parseAction(raw)
                if (a == null) {
                    onLog("Step $step: unparseable reply: ${raw.take(120)}")
                    history += "invalid reply"
                    lastAction = ""
                    lastTapXy = null
                    delay(1500); continue
                }
                val actionKey = "${a.action}:${a.value}"
                val needsVisionRightAway = a.action == "tap" && !isTargetInLabels(a.value, labels)
                if (!needsVisionRightAway &&
                    a.action in setOf("tap", "panel", "quick_tile", "type", "open", "back") &&
                    actionKey == lastAction
                ) {
                    onLog("Stopped: repeated ${a.action} '${a.value}' twice")
                    return false
                }
                onLog("Step $step: ${a.action} '${a.value}' - ${a.reason}")
                history += actionKey
                lastFailed = false
                when (a.action) {
                    "done" -> { onLog("Done."); return true }
                    "ask_user" -> {
                        if (!confirm(a.reason)) { onLog("Stopped by user."); return false }
                        lastAction = ""
                        lastTapXy = null
                    }
                    "wait" -> {
                        lastAction = ""
                        lastTapXy = null
                    }
                    else -> {
                        if (a.action != "scroll") {
                            deadScrollStreak = 0
                        }
                        var useVision = needsVisionRightAway
                        var ok = false
                        if (!useVision) {
                            if (a.action == "scroll") preScrollHash = hash
                            if (a.action == "panel") {
                                val reqState = when (a.value.substringAfterLast('=', "").trim().lowercase()) {
                                    "on" -> true
                                    "off" -> false
                                    else -> null
                                }
                                val pr = svc.openPanel(a.value, onLog)
                                ok = pr.ok
                                if (!ok) {
                                    onLog("Stopped: panel failed. Not retrying.")
                                    return false
                                }
                                if (reqState != null && pr.verifiedState == reqState) {
                                    val (canFinish, needsHome) = postPanelCompletion(goal)
                                    if (canFinish) {
                                        if (needsHome) svc.home(onLog)
                                        onLog("Done.")
                                        return true
                                    }
                                }
                            } else {
                                ok = svc.execute(a.action, a.value, onLog)
                                if (!ok && a.action == "quick_tile") {
                                    onLog("Stopped: quick_tile failed. Not retrying.")
                                    return false
                                }
                                if (!ok && a.action == "tap") useVision = true
                            }
                        }
                        if (useVision) {
                            if (visionCalls >= MAX_VISION_CALLS) {
                                onLog("Stopped: vision cap ($MAX_VISION_CALLS screenshots) reached.")
                                return false
                            }
                            visionCalls++
                            onLog("  vision fallback ($visionCalls/$MAX_VISION_CALLS) for '${a.value}'")
                            val jpeg = svc.captureScreenJpegBase64(onLog)
                            if (jpeg == null) {
                                ok = false
                                lastAction = actionKey
                                lastTapXy = null
                            } else {
                                val vPrompt = buildVisionPrompt(goal, a.value, history.takeLast(8))
                                val vRaw = askWithImage(vPrompt, jpeg, onLog) ?: return false
                                val vd = parseVisionDecision(vRaw)
                                if (vd == null) {
                                    onLog("  vision unparseable: ${vRaw.take(120)}")
                                    ok = false
                                    lastAction = actionKey
                                    lastTapXy = null
                                } else if (vd.action == "done") {
                                    onLog("Step $step (vision): done - ${vd.reason}")
                                    val rLow = vd.reason.lowercase()
                                    val confirmed = ("already" in rLow || "satisfied" in rLow || "visibly" in rLow) &&
                                        ("on" in rLow || "off" in rLow || "enabled" in rLow || "disabled" in rLow)
                                    if (confirmed) {
                                        onLog("Done.")
                                        return true
                                    }
                                    onLog("  vision done rejected (reason did not confirm visible on/off state)")
                                    ok = false
                                    lastAction = actionKey
                                    lastTapXy = null
                                } else {
                                    val vKey = "tap_xy:${vd.x},${vd.y}"
                                    val prev = lastTapXy
                                    val repeatedXy = vKey == lastAction ||
                                        (prev != null && abs(vd.x - prev.first) <= 20 && abs(vd.y - prev.second) <= 20)
                                    if (repeatedXy) {
                                        onLog("Stopped: repeated tap_xy '(${vd.x},${vd.y})' twice - ${vd.reason}")
                                        return false
                                    }
                                    onLog("Step $step (vision): tap_xy (${vd.x},${vd.y}) - ${vd.reason}")
                                    ok = svc.execute("tap_xy", "${vd.x},${vd.y}", onLog)
                                    history[history.lastIndex] = "$vKey (${vd.reason.take(40)})"
                                    lastAction = vKey
                                    lastTapXy = vd.x to vd.y
                                }
                            }
                        } else {
                            if (ok && (a.action == "quick_tile" || a.action == "panel") &&
                                svc.lastQuickTileStatus.isNotEmpty()
                            ) {
                                history[history.lastIndex] = "$actionKey (${svc.lastQuickTileStatus})"
                            }
                            lastAction = if (a.action in setOf("tap", "panel", "quick_tile", "type", "open", "back")) {
                                actionKey
                            } else ""
                            lastTapXy = null
                        }
                        if (ok) failStreak = 0 else failStreak++
                        if (!ok) {
                            onLog("  failed (labels: $labels)")
                            history[history.lastIndex] += " (FAILED: no match)"
                            lastFailed = true
                        }
                        if (failStreak >= 3) { onLog("Stopped: 3 failed actions in a row."); return false }
                    }
                }
                delay(1500)
            }
            onLog("Reached max steps.")
            return false
        } catch (e: CancellationException) {
            onLog("Cancelled.")
            throw e
        } catch (e: Exception) {
            onLog("Error: ${e.javaClass.simpleName}: ${e.message?.take(120)}")
            return false
        }
    }

    private suspend fun ask(prompt: String, onLog: (String) -> Unit): String? =
        askModels(onLog) { it.generate(prompt) }

    private suspend fun askWithImage(prompt: String, jpegBase64: String, onLog: (String) -> Unit): String? =
        askModels(onLog) { it.generateWithImage(prompt, jpegBase64) }

    private suspend fun askModels(
        onLog: (String) -> Unit,
        call: suspend (LlmProvider) -> String,
    ): String? {
        for (model in MODELS) {
            val provider = providerFor(model)
            var attempt = 0
            var retries503 = 0
            var timeoutRetried = false
            while (true) {
                attempt++
                try {
                    return call(provider)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: LlmException) {
                    onLog("$model attempt $attempt: ${e.code} ${e.message?.take(80)}")
                    when {
                        e.code == 429 -> {
                            onLog("Quota exhausted for $model. Check AI Studio limits or enable billing.")
                            return null
                        }
                        e.code == 503 -> {
                            if (retries503 >= 3) break
                            delay(2000L shl retries503)
                            retries503++
                        }
                        e.code == -1 -> {
                            if (timeoutRetried) break
                            timeoutRetried = true
                        }
                        e.code in 400..499 -> return null
                        else -> break
                    }
                }
            }
        }
        onLog("All models failed. Try again in a few minutes.")
        return null
    }

    private fun buildVisionPrompt(goal: String, target: String, last: List<String>) = """
You are looking at an Android phone screenshot.
Goal: $goal
Target control missing from accessibility labels: $target
Last actions: ${if (last.isEmpty()) "none" else last.joinToString("; ")}

1. Only if the screenshot visibly shows that the goal is ALREADY satisfied and the target setting/switch is visibly ON (or OFF if the goal asked for off), reply with JSON only:
{"action":"done","reason":"Goal already satisfied: <state what the screenshot visibly shows as on/off>"}
2. Otherwise find the visual center of the control or switch widget to tap (for a toggle setting, aim directly at the pill switch on the right side of that row, not the header text). Coordinates x and y are integers 0..1000 normalized to the screenshot width and height (0,0 = top-left, 1000,1000 = bottom-right). Reply with JSON only:
{"action":"tap_xy","x":0,"y":0,"reason":"<what control you are tapping>"}
""".trimIndent()

    private fun buildPrompt(goal: String, screen: String, labels: String, last: List<String>) = """
You control an Android phone. Goal: $goal

Current screen:
${screen.take(3000)}
Visible tappable labels: $labels
Last actions: ${if (last.isEmpty()) "none" else last.joinToString("; ")}

Rules:
- Prefer open with a package name over tapping icons. Don't open unrelated screens.
- For Wi-Fi, use panel with value 'wifi=on' or 'wifi=off'. Don't open Settings or scroll to find Wi-Fi.
- For Bluetooth, Location, mobile data or airplane mode, use quick_tile with value '<label>=on' or '<label>=off'. Never tap a quick tile's switch directly with tap.
- Only say done after the current screen shows the goal's result (or after a completed panel or quick_tile in Last actions achieved the goal).
- If the target shows [on] or is already in the state the goal asks for, don't tap it. Say done.
- To change a setting on or off, tap its label. Check the [on]/[off] state first. If it already matches the goal, don't tap. For settings, use the Settings search bar to find the setting by name instead of guessing menu paths.
- Section headers (like 'Wi-Fi' above a card) are not tappable. Tap the row or switch label inside the card, e.g. 'Use Wi-Fi'.
- Check Last actions and don't repeat sub-steps already completed.
- If the target label appears in the visible labels, tap it. Never scroll to find something that is already visible.
- Scroll only inside a list that is visibly longer than the screen. Never scroll the home screen.
- Prefer labels from visible tappable labels; if the setting you need is on this screen (e.g. 'Use Wi-Fi') even if missing from visible tappable labels, still output tap with its name so visual fallback can tap it. Reply with JSON only.
- If a dialog or text field appears that the goal doesn't need, tap Cancel or Back. Never type unless the goal asks for text.
Actions: tap value=text; panel value=wifi=on|off; quick_tile value=<label>=on|off; type value=text; open value=package name or app name (e.g. Clock); scroll value=up|down; back value=""; home value=""; ask_user for sensitive or irreversible steps (reason = question).
Schema: $SCHEMA
""".trimIndent()
}