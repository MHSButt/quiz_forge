package com.hassan.quizforge.util

/** The file types a quiz can be exported as. */
enum class ExportFormat(val label: String, val mimeType: String, val extension: String) {
    /** A self-contained page that works as an interactive quiz in any browser. */
    HTML("Interactive quiz (.html)", "text/html", "html"),

    /** A printable sheet: questions, then an answer key with reasons. */
    PDF("Printable PDF", "application/pdf", "pdf")
}
