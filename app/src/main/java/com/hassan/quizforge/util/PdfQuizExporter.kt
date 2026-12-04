package com.hassan.quizforge.util

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.StaticLayout
import android.text.TextPaint
import com.hassan.quizforge.model.GeneratedQuiz
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes a [GeneratedQuiz] as a printable A4 PDF: questions first, then an answer key with the
 * reason for each correct answer. Uses Android's built-in [PdfDocument], so no extra library.
 */
object PdfQuizExporter {

    private const val PAGE_WIDTH = 595 // A4 in PostScript points
    private const val PAGE_HEIGHT = 842
    private const val MARGIN = 48f
    private val LETTERS = listOf("A", "B", "C", "D", "E", "F")

    fun write(quiz: GeneratedQuiz, out: OutputStream) {
        val doc = PdfDocument()
        try {
            val w = PageWriter(doc)
            val date = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())

            w.text("QuizForge quiz", paint(20f, bold = true, color = 0xFF3F51B5.toInt()), spaceAfter = 2f)
            w.text("Source: ${quiz.sourceFileName}   ·   $date", paint(10f, color = Color.GRAY), spaceAfter = 16f)

            if (quiz.mcqs.isNotEmpty()) {
                w.heading("Multiple-choice questions")
                quiz.mcqs.forEachIndexed { i, q ->
                    w.ensureSpace(90f)
                    w.text("${i + 1}. ${q.stem}", paint(12f, bold = true), spaceAfter = 4f)
                    q.options.forEachIndexed { j, option ->
                        w.text("${letter(j)})  $option", paint(11.5f), indent = 16f, spaceAfter = 2f)
                    }
                    w.gap(10f)
                }
            }

            if (quiz.shortAnswers.isNotEmpty()) {
                w.heading("Short-answer questions")
                quiz.shortAnswers.forEachIndexed { i, q ->
                    w.ensureSpace(60f)
                    w.text("${i + 1}. ${q.question}", paint(12f, bold = true), spaceAfter = 4f)
                    w.gap(36f) // room to write an answer on a printout
                }
            }

            w.newPage()
            if (quiz.mcqs.isNotEmpty()) {
                w.heading("Answer key - multiple choice")
                quiz.mcqs.forEachIndexed { i, q ->
                    w.ensureSpace(50f)
                    w.text(
                        "${i + 1}. ${letter(q.correctIndex)}) ${q.correctAnswer}",
                        paint(11.5f, bold = true, color = 0xFF2E7D32.toInt()),
                        spaceAfter = 2f
                    )
                    val reason = q.reasonFor(q.correctIndex).ifBlank { q.explanation }
                        .ifBlank { q.sourceSentence.trim().takeIf { it.isNotBlank() }?.let { "From the text: $it" }.orEmpty() }
                    if (reason.isNotBlank()) w.text(reason, paint(10.5f, color = Color.DKGRAY), indent = 16f, spaceAfter = 2f)
                    q.options.forEachIndexed { j, _ ->
                        val why = q.reasonFor(j)
                        if (j != q.correctIndex && why.isNotBlank()) {
                            w.text("${letter(j)} is wrong: $why", paint(10f, color = Color.GRAY), indent = 16f, spaceAfter = 1f)
                        }
                    }
                    w.gap(8f)
                }
            }
            if (quiz.shortAnswers.isNotEmpty()) {
                w.gap(8f)
                w.heading("Answer key - short answer")
                quiz.shortAnswers.forEachIndexed { i, q ->
                    w.ensureSpace(40f)
                    w.text("${i + 1}. ${q.question}", paint(11.5f, bold = true), spaceAfter = 2f)
                    w.text(q.answer, paint(11f, color = Color.DKGRAY), indent = 16f, spaceAfter = 8f)
                }
            }

            w.finish()
            doc.writeTo(out)
        } finally {
            doc.close()
        }
    }

    private fun letter(i: Int) = LETTERS.getOrElse(i) { (i + 1).toString() }

    private fun paint(size: Float, bold: Boolean = false, color: Int = Color.BLACK) =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            this.color = color
        }

    /** Lays text out line by line, starting a new page whenever the current one is full. */
    private class PageWriter(private val doc: PdfDocument) {
        private var page: PdfDocument.Page? = null
        private var pageNumber = 0
        private var y = MARGIN
        private val contentWidth = (PAGE_WIDTH - 2 * MARGIN).toInt()
        private val bottom = PAGE_HEIGHT - MARGIN
        private val footerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 9f
            color = Color.GRAY
        }

        fun newPage() {
            if (page != null && y == MARGIN) return // current page is still empty
            finishPage()
            pageNumber++
            page = doc.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, pageNumber).create())
            y = MARGIN
        }

        fun ensureSpace(height: Float) {
            if (page == null || y + height > bottom) newPage()
        }

        fun gap(height: Float) {
            y += height
        }

        fun heading(title: String) {
            ensureSpace(60f)
            text(title, paint(15f, bold = true, color = 0xFF3F51B5.toInt()), spaceAfter = 8f)
        }

        fun text(s: String, paint: TextPaint, indent: Float = 0f, spaceAfter: Float = 4f) {
            if (page == null) newPage()
            val width = contentWidth - indent.toInt()
            val layout = StaticLayout.Builder.obtain(s, 0, s.length, paint, width)
                .setLineSpacing(0f, 1.15f)
                .build()
            for (line in 0 until layout.lineCount) {
                val top = layout.getLineTop(line)
                val lineBottom = layout.getLineBottom(line)
                if (y + (lineBottom - top) > bottom) newPage()
                val canvas = page!!.canvas
                canvas.save()
                canvas.translate(MARGIN + indent, y - top)
                canvas.clipRect(0, top, width, lineBottom)
                layout.draw(canvas)
                canvas.restore()
                y += lineBottom - top
            }
            y += spaceAfter
        }

        fun finish() = finishPage()

        private fun finishPage() {
            val current = page ?: return
            current.canvas.drawText(
                "QuizForge  ·  page $pageNumber",
                MARGIN,
                PAGE_HEIGHT - MARGIN / 2,
                footerPaint
            )
            doc.finishPage(current)
            page = null
        }
    }
}
