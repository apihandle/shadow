package com.shadow.agent.live

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** Result of a live Gemini API key validation request. */
sealed interface ApiKeyVerification {
    data object Verified : ApiKeyVerification
    data class Failed(val message: String) : ApiKeyVerification
}

/**
 * Validates the user's Gemini API key with a real request:
 * GET https://generativelanguage.googleapis.com/v1beta/models?key=...
 * HTTP 200 means the key works. The key is never logged.
 */
object ApiKeyVerifier {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun verify(apiKey: String): ApiKeyVerification {
        val key = apiKey.trim()
        if (key.isEmpty()) {
            return ApiKeyVerification.Failed(
                "Pehle API key paste karo, phir Verify dabao."
            )
        }
        return withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url(
                        "https://generativelanguage.googleapis.com" +
                            "/v1beta/models?key=$key"
                    )
                    .get()
                    .build()
                client.newCall(request).execute().use { response ->
                    when {
                        response.isSuccessful -> ApiKeyVerification.Verified
                        response.code == 400 || response.code == 403 ->
                            ApiKeyVerification.Failed(
                                "Ye API key valid nahi lag rahi " +
                                    "(HTTP ${response.code}). Google AI " +
                                    "Studio se sahi key copy karke dobara " +
                                    "try karo."
                            )
                        response.code == 429 -> ApiKeyVerification.Failed(
                            "Rate limit hit ho gaya (HTTP 429). Ek minute " +
                                "ruk kar dobara try karo."
                        )
                        else -> ApiKeyVerification.Failed(
                            "Google ne jawab diya: HTTP ${response.code}. " +
                                "Dobara try karo."
                        )
                    }
                }
            } catch (e: IOException) {
                ApiKeyVerification.Failed(
                    "Internet nahi mil raha. Connection check karke " +
                        "dobara try karo."
                )
            }
        }
    }
}
