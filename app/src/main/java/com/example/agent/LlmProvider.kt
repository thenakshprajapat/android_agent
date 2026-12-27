package com.example.agent

interface LlmProvider {
    suspend fun generate(prompt: String): String
    suspend fun generateWithImage(prompt: String, jpegBase64: String): String =
        throw LlmException(0, "image not supported")
}