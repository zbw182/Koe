package com.flowvoice.android.ai

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

enum class FlowAction {
    APPEND,
    REPLACE_ALL,
    REPLACE_SELECTION,
    NOOP
}

data class FlowResult(
    val action: FlowAction,
    val text: String
)

data class DictationContext(
    val appName: String,
    val packageName: String,
    val fieldText: String,
    val selectedText: String,
    val screenText: String,
    val customDictionary: List<String>,
    val customStylePrompt: String,
    val autoCommandMode: Boolean,
    val forceCommandMode: Boolean
)

class GeminiClient {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun processAudio(
        apiKey: String,
        modelName: String,
        wavAudio: ByteArray,
        context: DictationContext
    ): Result<FlowResult> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Gemini API key is not set"))
        }

        try {
            val base64Audio = Base64.encodeToString(wavAudio, Base64.NO_WRAP)
            val systemPrompt = buildSystemPrompt(context)
            val userContextPrompt = buildUserContextPrompt(context)

            val requestJson = JSONObject().apply {
                put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemPrompt))
                    )
                )
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put(
                                "parts",
                                JSONArray()
                                    .put(JSONObject().put("text", userContextPrompt))
                                    .put(
                                        JSONObject().put(
                                            "inlineData",
                                            JSONObject()
                                                .put("mimeType", "audio/wav")
                                                .put("data", base64Audio)
                                        )
                                    )
                            )
                    )
                )
                put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.1)
                        .apply {
                            if (modelName.startsWith("gemini-3") || modelName.startsWith("gemini-4")) {
                                put(
                                    "thinkingConfig",
                                    JSONObject().put("thinkingLevel", "MINIMAL")
                                )
                            }
                        }
                        .put("responseMimeType", "application/json")
                        .put(
                            "responseSchema",
                            JSONObject()
                                .put("type", "OBJECT")
                                .put(
                                    "properties",
                                    JSONObject()
                                        .put(
                                            "action",
                                            JSONObject()
                                                .put("type", "STRING")
                                                .put(
                                                    "enum",
                                                    JSONArray()
                                                        .put("append")
                                                        .put("replace_all")
                                                        .put("replace_selection")
                                                        .put("noop")
                                                )
                                        )
                                        .put(
                                            "text",
                                            JSONObject().put("type", "STRING")
                                        )
                                )
                                .put(
                                    "required",
                                    JSONArray().put("action").put("text")
                                )
                        )
                )
            }

            val url =
                "https://generativelanguage.googleapis.com/v1beta/models/${modelName}:generateContent?key=${apiKey}"
            val request = Request.Builder()
                .url(url)
                .post(requestJson.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val bodyStr = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val errMsg = parseErrorMessage(bodyStr) ?: "HTTP ${response.code}"
                    return@withContext Result.failure(RuntimeException("Gemini API error: $errMsg"))
                }

                val root = JSONObject(bodyStr)
                val candidates = root.optJSONArray("candidates")
                if (candidates == null || candidates.length() == 0) {
                    return@withContext Result.failure(RuntimeException("Empty response from Gemini"))
                }
                val parts = candidates.getJSONObject(0)
                    .optJSONObject("content")
                    ?.optJSONArray("parts")
                val rawText = parts?.optJSONObject(0)?.optString("text").orEmpty().trim()
                if (rawText.isEmpty()) {
                    return@withContext Result.success(FlowResult(FlowAction.NOOP, ""))
                }

                val parsed = JSONObject(rawText)
                val actionStr = parsed.optString("action", "append").lowercase()
                val text = parsed.optString("text", "")
                val action = when (actionStr) {
                    "replace_all" -> FlowAction.REPLACE_ALL
                    "replace_selection" -> FlowAction.REPLACE_SELECTION
                    "noop" -> FlowAction.NOOP
                    else -> FlowAction.APPEND
                }
                Result.success(FlowResult(action, text))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun testConnection(apiKey: String, modelName: String): Result<String> =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("API key is empty"))
            }
            try {
                val requestJson = JSONObject().apply {
                    put(
                        "contents",
                        JSONArray().put(
                            JSONObject().put(
                                "parts",
                                JSONArray().put(JSONObject().put("text", "Reply with OK"))
                            )
                        )
                    )
                    put("generationConfig", JSONObject().put("maxOutputTokens", 8))
                }
                val url =
                    "https://generativelanguage.googleapis.com/v1beta/models/${modelName}:generateContent?key=${apiKey}"
                val request = Request.Builder()
                    .url(url)
                    .post(requestJson.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val bodyStr = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val errMsg = parseErrorMessage(bodyStr) ?: "HTTP ${response.code}"
                        return@withContext Result.failure(RuntimeException(errMsg))
                    }
                    Result.success("Connected to $modelName")
                }
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private fun buildSystemPrompt(ctx: DictationContext): String {
        val sb = StringBuilder()
        sb.appendLine(
            """
            You are Koe, an intelligent voice-to-text dictation and text-editing engine (like Wispr Flow).
            Listen to the user's audio and return a JSON object with fields "action" and "text".

            CORE DICTATION RULES:
            1. Transcribe accurately, removing filler words (um, uh, ah, like, you know), stutters, and false starts.
            2. Resolve mid-sentence self-corrections naturally (e.g. "let's meet at 3, actually make that 4" -> "Let's meet at 4.").
            3. Add natural punctuation, capitalization, line breaks, and numbered/bulleted lists when the user dictates a list.
            4. Match the tone of the active app (e.g., casual & concise in messaging apps like WhatsApp/Telegram/Messages/Discord, polished in Gmail/Docs/LinkedIn, technical in code/terminal apps).
            5. NEVER add conversational preamble or commentary (no "Sure!", no "Here is your text:"). Output ONLY the final text to insert.
            6. If the audio is silent, noise-only, or unintelligible, return {"action": "noop", "text": ""}.
            """.trimIndent()
        )

        if (ctx.forceCommandMode) {
            sb.appendLine()
            sb.appendLine(
                """
                COMMAND / REWRITE MODE (FORCED):
                The user is giving a voice instruction to transform the existing text (or selected text if provided).
                Apply their spoken instruction directly to the text and return the rewritten result.
                - If selected text is provided, use action "replace_selection".
                - Otherwise, use action "replace_all".
                """.trimIndent()
            )
        } else if (ctx.autoCommandMode) {
            sb.appendLine()
            sb.appendLine(
                """
                AUTO COMMAND / REWRITE DETECTION:
                - If there is selected text OR existing text in the field, AND the user's speech is clearly an editing command about that text (e.g. "make this shorter", "make it sound more polite", "fix the grammar", "rewrite as bullet points", "translate this to Spanish", "delete the last sentence"), transform the text and return:
                  - "replace_selection" if selected text was provided
                  - "replace_all" if modifying the whole field
                - Otherwise, treat the speech as normal dictation to insert at the cursor and return action "append" with ONLY the newly spoken text.
                """.trimIndent()
            )
        } else {
            sb.appendLine()
            sb.appendLine("Always use action \"append\" (or \"noop\" if silent).")
        }

        if (ctx.customDictionary.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("CUSTOM VOCABULARY (always prefer these exact spellings when heard):")
            sb.appendLine(ctx.customDictionary.joinToString(", "))
        }

        if (ctx.customStylePrompt.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("USER STYLE PREFERENCES:")
            sb.appendLine(ctx.customStylePrompt)
        }

        return sb.toString()
    }

    private fun buildUserContextPrompt(ctx: DictationContext): String {
        val sb = StringBuilder()
        sb.appendLine("Active app: ${ctx.appName.ifBlank { "Unknown" }} (${ctx.packageName})")
        if (ctx.selectedText.isNotBlank()) {
            sb.appendLine("Selected text in field: \"\"\"${ctx.selectedText}\"\"\"")
        }
        if (ctx.fieldText.isNotBlank()) {
            sb.appendLine("Current text in field: \"\"\"${ctx.fieldText}\"\"\"")
        }
        if (ctx.screenText.isNotBlank()) {
            sb.appendLine("Visible screen context (for spelling names/jargon & tone):")
            sb.appendLine("\"\"\"${ctx.screenText}\"\"\"")
        }
        sb.appendLine("Process the attached voice audio now.")
        return sb.toString()
    }

    private fun parseErrorMessage(body: String): String? {
        return try {
            JSONObject(body).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
