package com.example.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class Action(val action: String, val value: String = "", val reason: String = "")

private val json = Json { ignoreUnknownKeys = true; isLenient = true }

fun parseAction(raw: String): Action? {
    val cleaned = raw.trim()
        .removePrefix("```json").removePrefix("```")
        .removeSuffix("```").trim()
    return try {
        json.decodeFromString<Action>(cleaned)
    } catch (e: Exception) {
        null
    }
}