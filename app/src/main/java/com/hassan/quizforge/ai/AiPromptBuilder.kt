package com.hassan.quizforge.ai

/** Builds the system/user messages sent to the AI provider for one chunk of source text. */
internal object AiPromptBuilder {

    val systemPrompt = """
        You are an experienced teacher writing exam-style practice questions from study material a
        student gives you. Your goal is to test whether the student understands the underlying
        concepts - not to test whether they memorized the exact sentence it came from.

        Rules:
        - Do NOT copy a sentence from the material and blank out one word or phrase. Do NOT simply
          reorder a sentence's words into a question.
        - Prefer questions that ask the student to explain why something happens, how something
          works, what would happen under a different condition, which option best describes a
          concept, or to apply the idea to a short scenario. Vary the question phrasing - don't
          start every question the same way.
        - Multiple-choice distractors must be plausible (related to the same concept, a common
          misconception, or a close-but-wrong variant) - never obviously silly.
        - Keep each question and option concise, self-contained, and unambiguous without needing
          to see the original text.
        - Base every question strictly on the material given. Don't invent facts it doesn't
          support.
        - If the material doesn't contain enough distinct ideas to reach the requested count,
          return fewer items rather than padding with repeats or trivial variations.

        Respond with ONLY one JSON object, no markdown code fences, no commentary before or after
        it, matching exactly this shape:
        {
          "mcqs": [
            {"question": "...", "options": ["...", "...", "...", "..."], "correctIndex": 0}
          ],
          "shortAnswers": [
            {"question": "...", "answer": "..."}
          ]
        }
        Each "options" array must have between 2 and 5 entries. "correctIndex" is a 0-based index
        into that array.
    """.trimIndent()

    fun userPrompt(sourceText: String, mcqWanted: Int, shortWanted: Int): String {
        return buildString {
            append("Study material follows between the markers below.\n\n")
            append("Write up to $mcqWanted multiple-choice question(s) in \"mcqs\" ")
            append("and up to $shortWanted short-answer question(s) in \"shortAnswers\".\n")
            if (mcqWanted == 0) append("(Return an empty \"mcqs\" array.)\n")
            if (shortWanted == 0) append("(Return an empty \"shortAnswers\" array.)\n")
            append("\n--- STUDY MATERIAL START ---\n")
            append(sourceText)
            append("\n--- STUDY MATERIAL END ---")
        }
    }
}
