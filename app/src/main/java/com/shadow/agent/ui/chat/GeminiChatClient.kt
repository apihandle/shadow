package com.shadow.agent.ui.chat

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Streaming Gemini text/multimodal client for the Chat tab
 * (v1.5.19): POST streamGenerateContent?alt=sse with the user's
 * own API key in the x-goog-api-key header (never in the URL,
 * never logged). The Base64 request body is built on
 * Dispatchers.Default, the call runs on IO; deltas are
 * delivered via [onDelta] on IO and the caller hops to Main.
 */
object GeminiChatClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    sealed interface Result {
        data class Ok(val fullText: String) : Result
        data class Failed(val message: String) : Result
    }

    suspend fun stream(
        apiKey: String,
        history: List<ChatLogic.Turn>,
        parts: List<ChatLogic.Part>,
        model: String = ChatLogic.CHAT_MODEL,
        generationConfig: ChatLogic.GenerationConfig? = null,
        systemInstruction: String = "",
        onDelta: (String) -> Unit
    ): Result {
        // A stale/deprecated saved model can never reach the API.
        val chatModel = ChatLogic.migrateChatModel(model)
        val key = apiKey.trim()
        if (key.isEmpty()) {
            return Result.Failed(
                "Pehle Settings me Gemini API key add karo."
            )
        }
        // Base64 + JSON body building is CPU-heavy (a 20 MB
        // attachment set becomes a ~27 MB string): it must
        // never run on the caller's Main thread (ANR). Build
        // on Default, execute on IO.
        val request = withContext(Dispatchers.Default) {
            val body = ChatLogic.buildRequestJson(
                history, parts, chatModel, generationConfig,
                systemInstruction
            )
            Request.Builder()
                .url(
                    "https://generativelanguage.googleapis.com" +
                        "/v1beta/models/$chatModel" +
                        ":streamGenerateContent?alt=sse"
                )
                .header("x-goog-api-key", key)
                .post(
                    body.toRequestBody(
                        "application/json".toMediaType()
                    )
                )
                .build()
        }
        return withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { response ->
                    val responseBody = response.body
                    if (!response.isSuccessful || responseBody == null) {
                        val errorText = runCatching {
                            responseBody?.string().orEmpty()
                        }.getOrDefault("")
                        val detail = ChatLogic
                            .parseErrorMessage(errorText)
                        return@use Result.Failed(
                            when (response.code) {
                                400, 403 ->
                                    "Gemini ne request reject ki " +
                                        "(HTTP ${response.code}). " +
                                        (detail ?: "API key / file " +
                                            "check karo.")
                                429 ->
                                    "Rate limit hit ho gaya " +
                                        "(HTTP 429). Ek minute ruk " +
                                        "kar dobara try karo."
                                else ->
                                    "Gemini ne jawab diya: HTTP " +
                                        "${response.code}. " +
                                        (detail ?: "Dobara try karo.")
                            }
                        )
                    }
                    val full = StringBuilder()
                    responseBody.source().use { source ->
                        while (!source.exhausted()) {
                            val line = source.readUtf8Line() ?: break
                            val delta = ChatLogic.parseSseDataLine(line)
                            if (delta != null) {
                                full.append(delta)
                                onDelta(delta)
                            }
                        }
                    }
                    if (full.isEmpty()) {
                        Result.Failed(
                            "Gemini se khaali jawab aaya. " +
                                "Dobara try karo."
                        )
                    } else {
                        Result.Ok(full.toString())
                    }
                }
            } catch (e: IOException) {
                Result.Failed(
                    "Internet nahi mil raha. Connection check " +
                        "karke dobara try karo."
                )
            }
        }
    }
}
