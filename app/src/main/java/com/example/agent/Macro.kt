package com.example.agent

import kotlinx.serialization.Serializable

@Serializable
data class MacroStep(val action: String, val value: String)

@Serializable
data class Macro(val name: String, val slots: List<String> = emptyList(), val steps: List<MacroStep>)