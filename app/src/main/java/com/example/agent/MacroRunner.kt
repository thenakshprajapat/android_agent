package com.example.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

object MacroRunner {
    suspend fun run(
        macro: Macro,
        slotValues: Map<String, String>,
        svc: AgentService,
        onLog: (String) -> Unit,
    ): Boolean {
        macro.slots.firstOrNull { slotValues[it].isNullOrBlank() }?.let {
            onLog("Macro ${macro.name}: missing slot '$it'")
            return false
        }
        try {
            macro.steps.forEachIndexed { i, step ->
                coroutineContext.ensureActive()
                val optional = step.value.startsWith("?")
                var v = step.value.removePrefix("?")
                for ((k, s) in slotValues) v = v.replace("{$k}", s)
                val errLog: (String) -> Unit = if (optional) ({}) else onLog
                var ok = when (step.action) {
                    "digits" -> {
                        var allOk = v.isNotEmpty()
                        for ((idx, c) in v.withIndex()) {
                            coroutineContext.ensureActive()
                            var dOk = svc.tapText(c.toString(), {}, exact = true)
                            if (!dOk) {
                                delay(500)
                                dOk = svc.tapText(c.toString(), errLog, exact = true)
                            }
                            if (!dOk) { allOk = false; break }
                            if (idx < v.lastIndex) delay(300)
                        }
                        allOk
                    }
                    "tap_timer" -> {
                        var tOk = svc.tapTimerCard(v) {}
                        if (!tOk) {
                            delay(800)
                            tOk = svc.tapTimerCard(v, errLog)
                        }
                        tOk
                    }
                    else -> {
                        val canRetry = step.action == "tap" || step.action == "type"
                        var sOk = svc.execute(step.action, v, if (canRetry) ({}) else errLog)
                        if (!sOk && canRetry) {
                            delay(800)
                            sOk = svc.execute(step.action, v, errLog)
                        }
                        sOk
                    }
                }
                val label = v.removePrefix("=")
                if (!ok && optional) {
                    val why = when {
                        label.equals("Save", ignoreCase = true) -> "Save not shown, alarm likely saved by OK"
                        label.equals("Alarms", ignoreCase = true) || label.equals("Timers", ignoreCase = true) ->
                            "$label tab already active"
                        else -> "$label not shown"
                    }
                    onLog("${i + 1}/${macro.steps.size} ${step.action} '$label' skipped (optional: $why)")
                } else {
                    onLog("${i + 1}/${macro.steps.size} ${step.action} '$label' ${if (ok) "ok" else "FAILED"}")
                    if (!ok) {
                        onLog("Macro stopped at step ${i + 1}")
                        return false
                    }
                }
                delay(if (step.action == "open") 1500 else 800)
            }
            onLog("Macro ${macro.name} done.")
            return true
        } catch (e: CancellationException) {
            onLog("Cancelled.")
            throw e
        } catch (e: Exception) {
            onLog("Error: ${e.javaClass.simpleName}: ${e.message?.take(120)}")
            return false
        }
    }
}