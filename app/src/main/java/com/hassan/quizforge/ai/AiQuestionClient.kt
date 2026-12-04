package com.hassan.quizforge.ai

import com.hassan.quizforge.model.GeneratedQuiz
import com.hassan.quizforge.model.McqQuestion
import com.hassan.quizforge.model.ShortAnswerQuestion
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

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
        shortAnswerCount: Int
    ): GeneratedQuiz {
        if (!settings.isConfigured) throw AiGenerationException.NotConfigured()
        if (sourceText.isBlank() || (mcqCount <= 0 && shortAnswerCount <= 0)) {
            return GeneratedQuiz(sourceFileName = "", mcqs = emptyList(), shortAnswers = emptyList())
        }

        val chunks = chunkText(sourceText, CHUNK_CHAR_BUDGET).take(MAX_CHUNKS)
        val mcqs = mutableListOf<McqQuestion>()
        val shorts = mutableListOf<ShortAnswerQuestion>()

        for (chunk in chunks) {
            val remainingMcq = mcqCount - mcqs.size
            val remainingShort = shortAnswerCount - shorts.size
            if (remainingMcq <= 0 && remainingShort <= 0) break

            val wantMcq = remainingMcq.coerceIn(0, PER_CHUNK_CAP)
            val wantShort = remainingShort.coerceIn(0, PER_CHUNK_CAP)

            val result = callChunk(settings, chunk, wantMcq, wantShort)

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

    private suspend fun callChunk(
        settings: AiSettings,
        sourceChunk: String,
        mcqWanted: Int,
        shortWanted: Int
    ): ChunkResult = withContext(Dispatchers.IO) {
        val messages = JSONArray().apply {
            put(JSONObject().put("role", "system").put("content", AiPromptBuilder.systemPrompt))
            put(
                JSONObject().put("role", "user")
                    .put("content", AiPromptBuilder.userPrompt(sourceChunk, mcqWanted, shortWanted))
            )
        }
        val requestJson = JSONObject()
            .put("model", settings.model)
            .put("messages", messages)
            .put("temperature", 0.7)

        val url = settings.baseUrl.trimEnd('/') + "/chat/completions"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer ${settings.apiKey}")
            .addHeader("Content-Type", "application/json")
            .post(requestJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val responseBody = try {
            httpClient.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw AiGenerationException.Http(response.code, text.take(300))
                }
                text
            }
        } catch (e: IOException) {
            throw AiGenerationException.Network(e)
        }

        val content = extractMessageContent(responseBody)
            ?: throw AiGenerationException.Parsing(responseBody.take(300))

        parseQuestionsJson(content, mcqWanted, shortWanted)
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
