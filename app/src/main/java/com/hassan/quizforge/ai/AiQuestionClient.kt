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

    /**
     * Largest slice of source text sent in one request (about 15k tokens). The whole selection is
     * always covered: a long one is split into as many parts as it needs, never truncated.
     */
    private const val MAX_PART_CHARS = 60_000

    /**
     * Most questions of each type one request is asked for. Kept close to what models actually
     * deliver per reply (they tend to stop around 10-15), so the asks are met and replies stay fast.
     */
    private const val PER_PART_CAP = 15

    /** Extra passes that fill a shortfall after every part has been asked once. */
    private const val MAX_TOPUP_ROUNDS = 4

    /** A top-up pass adding fewer questions than this means the material is used up: stop. */
    private const val MIN_TOPUP_GAIN = 3

    /** Most already-written questions listed in one request as "don't repeat these". */
    private const val MAX_AVOID_LIST = 80

    /**
     * Upper bound on parts for one quiz. Past this, parts just get longer than [MAX_PART_CHARS]
     * (still far inside the model's context window) rather than making even more requests.
     */
    private const val MAX_PARTS = 40

    /** Tries per model for temporary failures (overload, rate limit, network) before moving on. */
    private const val ATTEMPTS_PER_MODEL = 5

    /** Longest single wait between retries, even if the provider asks for more. */
    private const val MAX_RETRY_DELAY_SECONDS = 30L

    /**
     * Minimum time between the starts of two requests, so a many-part quiz stays under free-tier
     * per-minute limits (about 15 requests a minute) instead of running into HTTP 429.
     */
    private const val MIN_REQUEST_GAP_MS = 4_500L

    /** When the last request was sent, for [MIN_REQUEST_GAP_MS]. */
    @Volatile private var lastRequestAt = 0L

    /** HTTP codes that mean "try again shortly": rate limited, overloaded, or a server hiccup. */
    private val TEMPORARY_HTTP_CODES = setOf(408, 429, 500, 502, 503, 504)

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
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

        val wanted = mcqCount + shortAnswerCount
        val partCount = maxOf(
            (sourceText.length + MAX_PART_CHARS - 1) / MAX_PART_CHARS,
            (maxOf(mcqCount, shortAnswerCount) + PER_PART_CAP - 1) / PER_PART_CAP
        ).coerceIn(1, MAX_PARTS)
        val parts = splitIntoParts(sourceText, partCount)
        // Spread the questions evenly over the parts, so every lecture in the selection gets some.
        val mcqQuota = spread(mcqCount, parts.size)
        val shortQuota = spread(shortAnswerCount, parts.size)

        val mcqs = mutableListOf<McqQuestion>()
        val shorts = mutableListOf<ShortAnswerQuestion>()
        // Questions written from each part, so a later request on the same part can be told
        // not to repeat them, and normalized stems of all questions, to drop duplicates.
        val askedByPart = List(parts.size) { mutableListOf<String>() }
        val seenStems = mutableSetOf<String>()
        // Index into settings.models of the model that last worked, so later parts start there.
        var modelIndex = 0
        // Questions a part was meant to write but didn't (too little material, or it failed):
        // later parts are asked for them on top of their own share.
        var mcqOwed = 0
        var shortOwed = 0
        var lastError: AiGenerationException? = null
        // Set when a part fails in a way retrying won't fix; no further parts are tried.
        var stop = false
        // Two requests in a row failing even after all their retries means the provider is down
        // or the quota is used up: stop there and keep what was written, rather than make the
        // user wait through the same failure for every remaining part.
        var consecutiveFailures = 0

        fun addResult(result: ChunkResult, partIndex: Int) {
            for (raw in result.mcqs) {
                if (mcqs.size >= mcqCount) break
                if (!seenStems.add(normalizeStem(raw.question))) continue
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
                askedByPart[partIndex] += raw.question
            }
            for (raw in result.shorts) {
                if (shorts.size >= shortAnswerCount) break
                if (!seenStems.add(normalizeStem(raw.question))) continue
                shorts += ShortAnswerQuestion(id = shorts.size, question = raw.question, answer = raw.answer)
                askedByPart[partIndex] += raw.question
            }
        }

        /**
         * Runs one request on part [index]; returns false if it failed even after retries and
         * backup models. Sets [stop] when no further request is worth making.
         */
        suspend fun runPart(index: Int, wantMcq: Int, wantShort: Int, label: String): Boolean {
            val ready = mcqs.size + shorts.size
            val report: (String) -> Unit = { status ->
                onProgress(AiProgress(ready, wanted, (ready + wantMcq + wantShort).coerceAtMost(wanted), status))
            }
            return try {
                val (usedModel, result) = callWithRetries(
                    settings, modelIndex, parts[index], wantMcq, wantShort,
                    askedByPart[index].takeLast(MAX_AVOID_LIST), label, report
                )
                modelIndex = usedModel
                addResult(result, index)
                consecutiveFailures = 0
                true
            } catch (e: AiGenerationException) {
                lastError = e
                // Wrong key, bad request...: retrying other parts won't help. With nothing written
                // yet, fail (the caller falls back to offline); otherwise keep what we have.
                if (!isWorthRetryingLater(e)) {
                    if (mcqs.isEmpty() && shorts.isEmpty()) throw e
                    stop = true
                }
                if (++consecutiveFailures >= 2) stop = true
                false
            }
        }

        val label = { i: Int -> if (parts.size > 1) " (part ${i + 1} of ${parts.size})" else "" }

        // Main pass: every part once, each asked for its share plus what earlier parts fell short.
        for (i in parts.indices) {
            if (stop) break
            val mcqBefore = mcqs.size
            val shortBefore = shorts.size
            val wantMcq = (mcqQuota[i] + mcqOwed).coerceAtMost(minOf(PER_PART_CAP, mcqCount - mcqs.size))
            val wantShort = (shortQuota[i] + shortOwed).coerceAtMost(minOf(PER_PART_CAP, shortAnswerCount - shorts.size))
            if (wantMcq <= 0 && wantShort <= 0) continue
            runPart(i, wantMcq, wantShort, label(i))
            mcqOwed = (mcqOwed + mcqQuota[i] - (mcqs.size - mcqBefore)).coerceAtLeast(0)
            shortOwed = (shortOwed + shortQuota[i] - (shorts.size - shortBefore)).coerceAtLeast(0)
        }

        // Top-up passes: models often write fewer questions than asked, and the last part's
        // shortfall has nowhere to go. Ask the parts with the fewest questions so far (failed
        // parts first) for whatever is still missing, telling each what it already wrote so it
        // moves on to other material. Stop once a pass adds almost nothing.
        for (round in 1..MAX_TOPUP_ROUNDS) {
            if (stop) break
            val missingAtStart = (mcqCount - mcqs.size) + (shortAnswerCount - shorts.size)
            if (missingAtStart <= 0) break
            val requests = ((maxOf(mcqCount - mcqs.size, shortAnswerCount - shorts.size) + PER_PART_CAP - 1) /
                PER_PART_CAP).coerceIn(1, parts.size)
            val chosen = parts.indices.sortedBy { askedByPart[it].size }.take(requests).sorted()
            for ((n, i) in chosen.withIndex()) {
                if (stop) break
                val left = chosen.size - n
                val missingMcq = mcqCount - mcqs.size
                val missingShort = shortAnswerCount - shorts.size
                if (missingMcq <= 0 && missingShort <= 0) break
                val wantMcq = ((missingMcq + left - 1) / left).coerceIn(0, PER_PART_CAP)
                val wantShort = ((missingShort + left - 1) / left).coerceIn(0, PER_PART_CAP)
                val topUpLabel = if (parts.size > 1) " (extra questions, part ${i + 1} of ${parts.size})" else " (extra questions)"
                runPart(i, wantMcq, wantShort, topUpLabel)
            }
            val added = missingAtStart - ((mcqCount - mcqs.size) + (shortAnswerCount - shorts.size))
            if (added < MIN_TOPUP_GAIN) break
        }

        if (mcqs.isEmpty() && shorts.isEmpty()) {
            throw lastError ?: AiGenerationException.Parsing("no usable questions were returned for this selection")
        }

        return GeneratedQuiz(sourceFileName = "", mcqs = mcqs, shortAnswers = shorts)
    }

    /** Lower-cased letters and digits only, so trivially re-worded duplicates are caught. */
    private fun normalizeStem(question: String): String =
        question.lowercase().filter { it.isLetterOrDigit() }

    /** Failures that may clear up by themselves, so a later part (or a second try) can still work. */
    private fun isWorthRetryingLater(e: AiGenerationException): Boolean = when (e) {
        is AiGenerationException.Http -> e.code in TEMPORARY_HTTP_CODES
        is AiGenerationException.Network, is AiGenerationException.Parsing -> true
        else -> false
    }

    /** [total] split into [parts] near-equal whole numbers. */
    private fun spread(total: Int, parts: Int): List<Int> =
        List(parts) { i -> total / parts + if (i < total % parts) 1 else 0 }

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
        alreadyAsked: List<String>,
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
                    return modelIndex to callChunk(settings, model, sourceChunk, mcqWanted, shortWanted, alreadyAsked)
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
                        val backoffSeconds = 3L shl (attempt - 1) // 3s, 6s, 12s, 24s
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
        shortWanted: Int,
        alreadyAsked: List<String>
    ): ChunkResult {
        val sinceLast = System.currentTimeMillis() - lastRequestAt
        if (sinceLast < MIN_REQUEST_GAP_MS) delay(MIN_REQUEST_GAP_MS - sinceLast)
        lastRequestAt = System.currentTimeMillis()

        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", AiPromptBuilder.systemPrompt))
            put(
                JSONObject().put("role", "user")
                    .put("content", AiPromptBuilder.userPrompt(sourceChunk, mcqWanted, shortWanted, alreadyAsked))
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

    /**
     * Splits [text] into [count] parts of roughly equal length, breaking at paragraph boundaries
     * where possible, so consecutive lectures stay together and the whole text is covered.
     */
    private fun splitIntoParts(text: String, count: Int): List<String> {
        if (count <= 1) return listOf(text)
        val target = (text.length + count - 1) / count

        // Paragraphs, with any single paragraph longer than a part cut into part-sized pieces.
        val pieces = text.split(Regex("\n{2,}")).flatMap { paragraph ->
            if (paragraph.length <= target) listOf(paragraph) else paragraph.chunked(target)
        }

        val parts = mutableListOf<String>()
        val current = StringBuilder()
        for (piece in pieces) {
            if (current.isNotEmpty() && current.length + piece.length > target && parts.size < count - 1) {
                parts += current.toString()
                current.clear()
            }
            if (current.isNotEmpty()) current.append("\n\n")
            current.append(piece)
        }
        if (current.isNotBlank()) parts += current.toString()
        return parts.filter { it.isNotBlank() }
    }
}
