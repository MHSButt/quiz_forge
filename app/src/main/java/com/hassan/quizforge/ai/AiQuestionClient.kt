package com.hassan.quizforge.ai

import com.hassan.quizforge.model.GeneratedQuiz
import com.hassan.quizforge.model.McqQuestion
import com.hassan.quizforge.model.ShortAnswerQuestion
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * A progress report from [AiQuestionClient.generate], for the loading screen.
 * [questionsReady] of [questionsWanted] are done; the request now running is expected to bring
 * that to [questionsExpectedAfterPart]. [status] is a human-readable line about what's happening
 * (which part is being written, or a retry countdown when the provider is busy).
 */
data class AiProgress(
    val questionsReady: Int,
    val questionsWanted: Int,
    val questionsExpectedAfterPart: Int,
    val status: String
)

/**
 * Talks to whichever OpenAI-compatible "chat completions" endpoint this build was configured with
 * (see [AiSettings]), asking it to turn a chunk of the user's own document text into conceptual MCQs and
 * short-answer questions. Only ever called when [AiSettings.isConfigured] is true; the caller
 * (QuizViewModel) is responsible for falling back to the offline generator on any failure here.
 */
object AiQuestionClient {

    /** Keep each request's source text comfortably inside a small free-tier context/quota. */
    private const val CHUNK_CHAR_BUDGET = 14_000

    /** Don't fire off an unbounded number of requests for a huge selection. */
    private const val MAX_CHUNKS = 6

    /** Cap how much one single request is asked to produce, so each call stays fast. */
    private const val PER_CHUNK_CAP = 12

    /** Tries per model for temporary failures (overload, rate limit, network) before moving on. */
    private const val ATTEMPTS_PER_MODEL = 4

    /** Longest single wait between retries, even if the provider asks for more. */
    private const val MAX_RETRY_DELAY_SECONDS = 20L

    /** HTTP codes that mean "try again shortly": rate limited, overloaded, or a server hiccup. */
    private val TEMPORARY_HTTP_CODES = setOf(408, 429, 500, 502, 503, 504)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private data class RawMcq(
        val question: String,
        val options: List<String>,
        val reasons: List<String>,
        val correctIndex: Int,
        val explanation: String
    )
    private data class RawShort(val question: String, val answer: String)
    private data class ChunkResult(val mcqs: List<RawMcq>, val shorts: List<RawShort>)

    suspend fun generate(
        settings: AiSettings,
        sourceText: String,
        mcqCount: Int,
        shortAnswerCount: Int,
        onProgress: (AiProgress) -> Unit = {}
    ): GeneratedQuiz {
        if (!settings.isConfigured) throw AiGenerationException.NotConfigured()
        if (sourceText.isBlank() || (mcqCount <= 0 && shortAnswerCount <= 0)) {
            return GeneratedQuiz(sourceFileName = "", mcqs = emptyList(), shortAnswers = emptyList())
        }

        val chunks = chunkText(sourceText, CHUNK_CHAR_BUDGET).take(MAX_CHUNKS)
        val mcqs = mutableListOf<McqQuestion>()
        val shorts = mutableListOf<ShortAnswerQuestion>()
        // Index into settings.models of the model that last worked, so later chunks start there.
        var modelIndex = 0
        val wanted = mcqCount + shortAnswerCount
        // Each request asks for at most PER_CHUNK_CAP of each type, so this is how many requests
        // the quiz should take if every one of them delivers in full.
        val estimatedParts = ((maxOf(mcqCount, shortAnswerCount) + PER_CHUNK_CAP - 1) / PER_CHUNK_CAP)
            .coerceIn(1, chunks.size)

        for ((chunkIndex, chunk) in chunks.withIndex()) {
            val remainingMcq = mcqCount - mcqs.size
            val remainingShort = shortAnswerCount - shorts.size
            if (remainingMcq <= 0 && remainingShort <= 0) break

            val wantMcq = remainingMcq.coerceIn(0, PER_CHUNK_CAP)
            val wantShort = remainingShort.coerceIn(0, PER_CHUNK_CAP)

            val part = chunkIndex + 1
            val parts = maxOf(estimatedParts, part)
            val ready = mcqs.size + shorts.size
            val partLabel = if (parts > 1) " (part $part of $parts)" else ""
            val report: (String) -> Unit = { status ->
                onProgress(AiProgress(ready, wanted, (ready + wantMcq + wantShort).coerceAtMost(wanted), status))
            }

            val result = try {
                callWithRetries(settings, modelIndex, chunk, wantMcq, wantShort, partLabel, report)
                    .also { modelIndex = it.first }
                    .second
            } catch (e: AiGenerationException) {
                // A later chunk failing shouldn't throw away questions already written for
                // earlier ones: return a shorter AI quiz rather than none at all.
                if (mcqs.isNotEmpty() || shorts.isNotEmpty()) break
                throw e
            }

            for (raw in result.mcqs) {
                if (mcqs.size >= mcqCount) break
                val order = raw.options.indices.shuffled()
                val shuffledOptions = order.map { raw.options[it] }
                val shuffledReasons = if (raw.reasons.size == raw.options.size) {
                    order.map { raw.reasons[it] }
                } else {
                    emptyList()
                }
                val newCorrectIndex = order.indexOf(raw.correctIndex)
                if (newCorrectIndex < 0) continue
                mcqs += McqQuestion(
                    id = mcqs.size,
                    stem = raw.question,
                    options = shuffledOptions,
                    correctIndex = newCorrectIndex,
                    sourceSentence = "",
                    explanation = raw.explanation,
                    optionReasons = shuffledReasons
                )
            }
            for (raw in result.shorts) {
                if (shorts.size >= shortAnswerCount) break
                shorts += ShortAnswerQuestion(id = shorts.size, question = raw.question, answer = raw.answer)
            }
        }

        if (mcqs.isEmpty() && shorts.isEmpty()) {
            throw AiGenerationException.Parsing("no usable questions were returned for this selection")
        }

        return GeneratedQuiz(sourceFileName = "", mcqs = mcqs, shortAnswers = shorts)
    }

    /**
     * Calls the provider for one chunk, retrying temporary failures (overloaded model, rate
     * limit, network blip) with growing waits, then moving on to the next model in
     * [AiSettings.models]. Returns the index of the model that answered, and its result.
     */
    private suspend fun callWithRetries(
        settings: AiSettings,
        firstModelIndex: Int,
        sourceChunk: String,
        mcqWanted: Int,
        shortWanted: Int,
        partLabel: String,
        report: (String) -> Unit
    ): Pair<Int, ChunkResult> {
        var lastError: AiGenerationException? = null
        for (modelIndex in firstModelIndex until settings.models.size) {
            val model = settings.models[modelIndex]
            val switched = modelIndex != firstModelIndex
            for (attempt in 1..ATTEMPTS_PER_MODEL) {
                report(
                    buildString {
                        append("Writing questions with AI$partLabel…")
                        if (switched) append("\nUsing backup model $model.")
                        if (attempt > 1) append("\nAttempt $attempt of $ATTEMPTS_PER_MODEL.")
                    }
                )
                try {
                    return modelIndex to callChunk(settings, model, sourceChunk, mcqWanted, shortWanted)
                } catch (e: AiGenerationException) {
                    lastError = e
                    val temporary = when (e) {
                        is AiGenerationException.Http -> e.code in TEMPORARY_HTTP_CODES
                        is AiGenerationException.Network -> true
                        // A malformed reply is often a one-off; one more try is worth it.
                        is AiGenerationException.Parsing -> attempt == 1
                        else -> false
                    }
                    // 404: this model name doesn't exist (any more) - go straight to the next one.
                    val tryNextModel = e is AiGenerationException.Http && e.code == 404
                    if (tryNextModel) break
                    if (!temporary) throw e
                    if (attempt < ATTEMPTS_PER_MODEL) {
                        val backoffSeconds = 3L shl (attempt - 1) // 3s, 6s, 12s
                        val askedSeconds = (e as? AiGenerationException.Http)?.retryAfterSeconds
                        val waitSeconds = (askedSeconds ?: backoffSeconds).coerceIn(1, MAX_RETRY_DELAY_SECONDS)
                        val why = when (e) {
                            is AiGenerationException.Http -> when (e.code) {
                                429 -> "The AI provider is rate-limiting requests (HTTP 429)."
                                503 -> "The AI model is overloaded right now (HTTP 503)."
                                else -> "The AI provider had a hiccup (HTTP ${e.code})."
                            }
                            is AiGenerationException.Network -> "Couldn't reach the AI provider."
                            else -> "The AI's reply was garbled."
                        }
                        // Count down one second at a time so the user can see it's still alive.
                        for (left in waitSeconds downTo 1) {
                            report("$why\nTrying again in $left s$partLabel (attempt ${attempt + 1} of $ATTEMPTS_PER_MODEL)…")
                            delay(1_000)
                        }
                    }
                }
            }
        }
        throw lastError ?: AiGenerationException.NotConfigured()
    }

    private suspend fun callChunk(
        settings: AiSettings,
        model: String,
        sourceChunk: String,
        mcqWanted: Int,
        shortWanted: Int
    ): ChunkResult {
        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", AiPromptBuilder.systemPrompt))
            put(
                JSONObject().put("role", "user")
                    .put("content", AiPromptBuilder.userPrompt(sourceChunk, mcqWanted, shortWanted))
            )
        }
        val requestJson = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.7)

        val url = settings.baseUrl.trimEnd('/') + "/chat/completions"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${settings.apiKey}")
            .addHeader("Content-Type", "application/json")
            .post(requestJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val (code, responseBody, retryAfter) = try {
            httpClient.newCall(request).await()
        } catch (e: IOException) {
            throw AiGenerationException.Network(e)
        }
        if (code !in 200..299) throw AiGenerationException.Http(code, responseBody.take(300), retryAfter)

        val content = extractMessageContent(responseBody)
            ?: throw AiGenerationException.Parsing(responseBody.take(300))

        return parseQuestionsJson(content, mcqWanted, shortWanted)
    }

    /**
     * Runs the call on OkHttp's own threads and suspends until it finishes. Unlike a blocking
     * execute(), cancelling the coroutine (the user tapping "Stop") cancels the HTTP request too.
     * Returns the status code, body text and Retry-After seconds.
     */
    private suspend fun Call.await(): Triple<Int, String, Long?> = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        Triple(
                            it.code,
                            it.body?.string().orEmpty(),
                            it.header("Retry-After")?.trim()?.toLongOrNull()
                        )
                    }
                    if (cont.isActive) cont.resume(result)
                } catch (e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        })
    }

    private fun extractMessageContent(responseBody: String): String? = runCatching {
        val root = JSONObject(responseBody)
        val choices = root.optJSONArray("choices") ?: return@runCatching null
        if (choices.length() == 0) return@runCatching null
        val message = choices.getJSONObject(0).optJSONObject("message") ?: return@runCatching null
        message.optString("content").ifBlank { null }
    }.getOrNull()

    private fun parseQuestionsJson(content: String, mcqWanted: Int, shortWanted: Int): ChunkResult {
        val jsonText = stripToJsonObject(content)
        val root = try {
            JSONObject(jsonText)
        } catch (e: JSONException) {
            throw AiGenerationException.Parsing(content.take(300))
        }

        val mcqs = mutableListOf<RawMcq>()
        root.optJSONArray("mcqs")?.let { arr ->
            for (i in 0 until arr.length()) {
                if (mcqs.size >= mcqWanted) break
                val obj = arr.optJSONObject(i) ?: continue
                val question = obj.optString("question").trim()
                val optsArr = obj.optJSONArray("options") ?: continue
                val options = (0 until optsArr.length()).map { optsArr.optString(it).trim() }
                if (question.isBlank() || looksLikeFillInTheBlank(question)) continue
                if (options.size < 2 || options.any { it.isBlank() }) continue
                if (options.map { it.lowercase() }.distinct().size != options.size) continue
                val correctIndex = obj.optInt("correctIndex", -1)
                if (correctIndex !in options.indices) continue
                val reasonsArr = obj.optJSONArray("reasons")
                val reasons = if (reasonsArr != null && reasonsArr.length() == options.size) {
                    (0 until reasonsArr.length()).map { reasonsArr.optString(it).trim() }
                } else {
                    emptyList()
                }
                val explanation = obj.optString("explanation").trim()
                mcqs += RawMcq(question, options, reasons, correctIndex, explanation)
            }
        }

        val shorts = mutableListOf<RawShort>()
        root.optJSONArray("shortAnswers")?.let { arr ->
            for (i in 0 until arr.length()) {
                if (shorts.size >= shortWanted) break
                val obj = arr.optJSONObject(i) ?: continue
                val question = obj.optString("question").trim()
                val answer = obj.optString("answer").trim()
                if (question.isBlank() || answer.isBlank() || looksLikeFillInTheBlank(question)) continue
                shorts += RawShort(question, answer)
            }
        }

        return ChunkResult(mcqs, shorts)
    }

    /** Rejects cloze-style questions even if the model ignores the prompt's rule against them. */
    private fun looksLikeFillInTheBlank(question: String): Boolean =
        question.contains("__") || question.contains("…") || question.contains("...")

    /** Strips a ```json ... ``` (or plain ``` ... ```) fence some models wrap their output in. */
    private fun stripToJsonObject(raw: String): String {
        var text = raw.trim()
        if (text.startsWith("```")) {
            text = text.removePrefix("```json").removePrefix("```json\n").removePrefix("```").trim()
            if (text.endsWith("```")) text = text.removeSuffix("```").trim()
        }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) throw AiGenerationException.Parsing(raw.take(300))
        return text.substring(start, end + 1)
    }

    /** Splits on paragraph breaks, packing as much as fits under [maxChars] per chunk. */
    private fun chunkText(text: String, maxChars: Int): List<String> {
        if (text.length <= maxChars) return listOf(text)

        val paragraphs = text.split(Regex("\n{2,}"))
        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        fun flush() {
            if (current.isNotEmpty()) {
                chunks += current.toString()
                current.clear()
            }
        }

        for (paragraph in paragraphs) {
            if (paragraph.length > maxChars) {
                flush()
                var start = 0
                while (start < paragraph.length) {
                    val end = (start + maxChars).coerceAtMost(paragraph.length)
                    chunks += paragraph.substring(start, end)
                    start = end
                }
                continue
            }
            if (current.length + paragraph.length + 2 > maxChars) flush()
            if (current.isNotEmpty()) current.append("\n\n")
            current.append(paragraph)
        }
        flush()

        return chunks
    }
}
