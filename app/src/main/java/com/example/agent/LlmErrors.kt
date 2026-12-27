package com.example.agent

/** code = HTTP status, -1 for timeouts, 0 for other failures (empty/blocked/IO). */
class LlmException(val code: Int, msg: String) : Exception(msg)