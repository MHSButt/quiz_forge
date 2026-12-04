package com.hassan.quizforge.ai

/** Everything that can go wrong talking to the configured AI provider. */
sealed class AiGenerationException(message: String) : Exception(message) {
    class NotConfigured :
        AiGenerationException("AI mode isn't set up in this build (missing base URL, API key, or model).")

    class Network(cause: Throwable) :
        AiGenerationException("Couldn't reach the AI provider: ${cause.message ?: cause.javaClass.simpleName}")

    /** [retryAfterSeconds]: the provider's Retry-After header, when it sent one. */
    class Http(val code: Int, snippet: String, val retryAfterSeconds: Long? = null) :
        AiGenerationException("The AI provider returned an error (HTTP $code): $snippet")

    class Parsing(snippet: String) :
        AiGenerationException("The AI provider's response wasn't in the expected format: $snippet")
}
