package com.example.agent

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private fun prefs(): SharedPreferences {
        val key = MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        return EncryptedSharedPreferences.create(
            this, "secure_prefs", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = prefs()
        setContent { MaterialTheme { Screen(prefs) } }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Screen(prefs: SharedPreferences) {
        val scope = rememberCoroutineScope()
        var command by remember { mutableStateOf("") }
        var apiKey by remember { mutableStateOf(prefs.getString("api_key", "") ?: "") }
        var job by remember { mutableStateOf<Job?>(null) }
        var running by remember { mutableStateOf(false) }
        var pending by remember { mutableStateOf<Pair<String, CompletableDeferred<Boolean>>?>(null) }
        val logs = remember { mutableStateListOf<String>() }
        val listState = rememberLazyListState()

        LaunchedEffect(logs.size) {
            if (logs.isNotEmpty()) listState.animateScrollToItem(logs.lastIndex)
        }

        Column(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = command, onValueChange = { command = it },
                label = { Text("Say or type a command") }, modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it; prefs.edit().putString("api_key", it).apply() },
                label = { Text("Gemini API key") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Button(
                    enabled = running || command.isNotBlank(),
                    onClick = {
                        if (running) {
                            job?.cancel()
                        } else {
                            logs.clear()
                            val rawRoutes = Router.routeAll(command)
                            if (rawRoutes.isEmpty()) {
                                logs.add("Nothing to run")
                                return@Button
                            }
                            val macrosByName = MacroStore(this@MainActivity).load().associateBy { it.name }
                            val plan = ArrayList<Route>()
                            for (idx in rawRoutes.indices) {
                                val r = rawRoutes[idx]
                                val next = rawRoutes.getOrNull(idx + 1)
                                val redundantClock = r is Route.Goal &&
                                    r.text.lowercase() in setOf("open clock", "open the clock") &&
                                    next is Route.Macro &&
                                    macrosByName[next.name]?.steps?.firstOrNull()?.let {
                                        it.action == "open" && it.value.equals("Clock", ignoreCase = true)
                                    } == true
                                if (redundantClock) {
                                    logs.add("Skipped '${(r as Route.Goal).text}': Clock opens in next macro")
                                } else {
                                    plan += r
                                }
                            }
                            if (plan.isEmpty()) {
                                logs.add("Nothing to run")
                                return@Button
                            }
                            val key = apiKey.trim()
                            if (plan.any { it is Route.Goal } && key.isEmpty()) {
                                logs.add("Enter your Gemini API key")
                                return@Button
                            }
                            logs.add("Plan: ${plan.size} step(s)")
                            running = true
                            job = scope.launch {
                                try {
                                    if (AgentService.instance?.performGlobalAction(
                                            AccessibilityService.GLOBAL_ACTION_HOME
                                        ) == true
                                    ) {
                                        delay(800)
                                    }
                                    for ((i, step) in plan.withIndex()) {
                                        val n = i + 1
                                        val total = plan.size
                                        when (step) {
                                            is Route.Macro -> {
                                                logs.add("Clause $n/$total: macro ${step.name}")
                                                val macro = macrosByName[step.name]
                                                val svc = AgentService.instance
                                                if (macro == null) {
                                                    logs.add("Macro not found: ${step.name}")
                                                    logs.add("Sequence stopped at clause $n/$total")
                                                    break
                                                }
                                                if (svc == null) {
                                                    logs.add("Accessibility service not enabled.")
                                                    logs.add("Sequence stopped at clause $n/$total")
                                                    break
                                                }
                                                val ok = MacroRunner.run(macro, step.slotValues, svc) { logs.add(it) }
                                                if (!ok) {
                                                    logs.add("Sequence stopped at clause $n/$total")
                                                    break
                                                }
                                            }
                                            is Route.Goal -> {
                                                logs.add("Clause $n/$total: agent goal")
                                                val ok = AgentLoop { model -> GeminiProvider(key, model) }.run(
                                                    goal = step.text,
                                                    onLog = { logs.add(it) },
                                                    confirm = { msg ->
                                                        val d = CompletableDeferred<Boolean>()
                                                        pending = msg to d
                                                        try { d.await() } finally { pending = null }
                                                    },
                                                )
                                                if (!ok) {
                                                    logs.add("Sequence stopped at clause $n/$total")
                                                    break
                                                }
                                            }
                                        }
                                    }
                                } finally {
                                    running = false
                                }
                            }
                        }
                    },
                ) { Text(if (running) "Stop" else "Start") }
                OutlinedButton(onClick = {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }) { Text("Accessibility settings") }
                OutlinedButton(
                    enabled = logs.isNotEmpty(),
                    onClick = {
                        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("agent logs", logs.joinToString("\n")))
                        Toast.makeText(this@MainActivity, "Logs copied", Toast.LENGTH_SHORT).show()
                    },
                ) { Text("Copy logs") }
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState) {
                items(logs) { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }

        pending?.let { (msg, d) ->
            AlertDialog(
                onDismissRequest = { d.complete(false) },
                title = { Text("Confirm action") },
                text = { Text(msg) },
                confirmButton = { TextButton(onClick = { d.complete(true) }) { Text("Allow") } },
                dismissButton = { TextButton(onClick = { d.complete(false) }) { Text("Deny") } },
            )
        }
    }
}