package com.example.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit

class GeminiProvider(private val apiKey: String, private val model: String) : LlmProvider {

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    override suspend fun generate(prompt: String): String =
        sendParts(JSONArray().put(JSONObject().put("text", prompt)))

    override suspend fun generateWithImage(prompt: String, jpegBase64: String): String =
        sendParts(
            JSONArray()
                .put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject().put("mime_type", "image/jpeg").put("data", jpegBase64),
                    )
                )
                .put(JSONObject().put("text", prompt))
        )

    private suspend fun sendParts(reqParts: JSONArray): String = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", reqParts)))
            .put("generationConfig", JSONObject()
                .put("temperature", 0.2)
                .put("maxOutputTokens", 512))
            .toString()
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        try {
            val call = http.newCall(req)
            val cancelOnStop = currentCoroutineContext()[Job]
                ?.invokeOnCompletion { if (it is CancellationException) call.cancel() }
            try {
            call.execute().use { resp ->
                val s = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) throw LlmException(resp.code, s.take(200))
                val cand = JSONObject(s).optJSONArray("candidates")?.optJSONObject(0)
                    ?: throw LlmException(0, "No candidates (blocked?): ${s.take(200)}")
                val parts = cand.optJSONObject("content")?.optJSONArray("parts")
                    ?: throw LlmException(0, "Empty response, finishReason=${cand.optString("finishReason")}")
                (0 until parts.length())
                    .map { parts.getJSONObject(it) }
                    .filter { !it.optBoolean("thought", false) }
                    .joinToString("") { it.optString("text") }
            }
            } finally {
                cancelOnStop?.dispose()
            }
        } catch (e: InterruptedIOException) {
            throw LlmException(-1, "timeout")
        } catch (e: IOException) {
            throw LlmException(0, e.message ?: "io error")
        }
    }
}