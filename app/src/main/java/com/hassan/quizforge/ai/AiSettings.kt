package com.hassan.quizforge.ai

import com.hassan.quizforge.BuildConfig

/**
 * Configuration for the optional AI question mode. There is no in-app Settings screen: the values
 * are baked in at build time from the `AI_API_KEY` / `AI_BASE_URL` / `AI_MODEL` environment
 * variables (GitHub Actions secrets) or Gradle properties - see app/build.gradle.kts. A build made
 * without an `AI_API_KEY` has AI mode off and behaves exactly like the fully offline app.
 *
 * Any OpenAI-compatible "chat completions" endpoint works (Gemini's compatibility layer, Groq,
 * OpenRouter, Moonshot/Kimi, ...), so switching provider is just a matter of changing secrets.
 */
data class AiSettings(
    val baseUrl: String,
    val apiKey: String,
    /**
     * Models to use, in order of preference. AI_MODEL may list several, comma-separated
     * (e.g. "model-a,model-b"): if the first one is overloaded or unavailable, the next is tried.
     */
    val models: List<String>
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && apiKey.isNotBlank() && models.isNotEmpty()

    companion object {
        /** The configuration this APK was built with. */
        val fromBuild: AiSettings = AiSettings(
            baseUrl = BuildConfig.AI_BASE_URL,
            apiKey = BuildConfig.AI_API_KEY,
            models = BuildConfig.AI_MODEL.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        )
    }
}
