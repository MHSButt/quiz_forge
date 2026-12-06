package com.hassan.quizforge.ai

/** Builds the system/user messages sent to the AI provider for one chunk of source text. */
internal object AiPromptBuilder {

    val systemPrompt = """
        You are an experienced teacher writing exam-style practice questions from study material a
        student gives you. Your goal is to test whether the student understands the underlying
        concepts - not to test whether they memorized the exact sentence it came from.

        Rules:
        - NEVER write fill-in-the-blank questions: no "_____", no "...", no sentence with a
          missing word. Every question must be a complete, direct question ending with "?".
        - Do NOT copy a sentence from the material and simply reorder its words into a question.
        - Prefer questions that ask the student to explain why something happens, how something
          works, what would happen under a different condition, which option best describes a
          concept, or to apply the idea to a short scenario. Vary the question phrasing - don't
          start every question the same way.
        - Multiple-choice distractors must be plausible (related to the same concept, a common
          misconception, or a close-but-wrong variant) - never obviously silly. Exactly one option
          must be correct; all options must be the same kind of thing (all definitions, all
          names, all numbers...) and similar in length.
        - For every option give a one-sentence reason: for the correct option, why it is right;
          for each wrong option, why it is wrong (what it confuses or misstates).
        - For every short-answer question give a model answer of 1-3 sentences.
        - Keep each question and option concise, self-contained, and unambiguous without needing
          to see the original text.
        - Base every question strictly on the material given. Don't invent facts it doesn't
          support.
        - Always write the full number of questions asked for. To reach it without repeating
          yourself, cover the WHOLE material - not just its main headings but also its smaller
          details, definitions, examples, comparisons, causes and effects, processes, and
          applications - and mix easy, medium and hard questions. Never repeat a question or
          ask the same point twice in different words.

        Respond with ONLY one JSON object, no markdown code fences, no commentary before or after
        it, matching exactly this shape:
        {
          "mcqs": [
            {
              "question": "...?",
              "options": ["...", "...", "...", "..."],
              "reasons": ["why option 1 is right/wrong", "...", "...", "..."],
              "correctIndex": 0,
              "explanation": "one or two sentences on the concept behind the correct answer"
            }
          ],
          "shortAnswers": [
            {"question": "...?", "answer": "..."}
          ]
        }
        Each "options" array must have exactly 4 entries, and "reasons" must have one entry per
        option in the same order. "correctIndex" is a 0-based index into "options".
    """.trimIndent()

    fun userPrompt(
        sourceText: String,
        mcqWanted: Int,
        shortWanted: Int,
        alreadyAsked: List<String> = emptyList()
    ): String {
        return buildString {
            append("Study material follows between the markers below.\n\n")
            append("Write exactly $mcqWanted multiple-choice question(s) in \"mcqs\" ")
            append("and exactly $shortWanted short-answer question(s) in \"shortAnswers\".\n")
            if (mcqWanted == 0) append("(Return an empty \"mcqs\" array.)\n")
            if (shortWanted == 0) append("(Return an empty \"shortAnswers\" array.)\n")
            if (alreadyAsked.isNotEmpty()) {
                append("\nThese questions were already written from this material. Do NOT repeat them ")
                append("or test the same point again - pick other parts and details of the material:\n")
                for (q in alreadyAsked) append("- ").append(q).append('\n')
            }
            append("\n--- STUDY MATERIAL START ---\n")
            append(sourceText)
            append("\n--- STUDY MATERIAL END ---")
        }
    }
}
