package com.hassan.quizforge.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hassan.quizforge.model.GeneratedQuiz
import com.hassan.quizforge.ai.AiSettings
import com.hassan.quizforge.ui.components.LoadingOverlay
import com.hassan.quizforge.ui.screens.ConfigureScreen
import com.hassan.quizforge.ui.screens.HomeScreen
import com.hassan.quizforge.ui.screens.QuizScreen
import com.hassan.quizforge.util.ExportFormat
import com.hassan.quizforge.util.HtmlQuizExporter
import com.hassan.quizforge.util.PdfQuizExporter
import com.hassan.quizforge.viewmodel.AI_STOPPED_REASON
import com.hassan.quizforge.viewmodel.QuizViewModel
import com.hassan.quizforge.viewmodel.UiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PDF_MIME = "application/pdf"
private const val DOCX_MIME = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

/** Which top-level screen is showing, used only to drive the AnimatedContent transition below. */
private enum class ScreenKind { HOME, CONFIGURE, QUIZ }

@Composable
fun QuizForgeApp(viewModel: QuizViewModel = viewModel()) {
    val context = LocalContext.current
    val state = viewModel.uiState
    val scope = rememberCoroutineScope()
    // The quiz waiting to be written once the user has picked where to save it.
    var pendingExport by remember { mutableStateOf<GeneratedQuiz?>(null) }

    fun writeExport(uri: Uri?, format: ExportFormat) {
        val quiz = pendingExport
        pendingExport = null
        if (uri == null || quiz == null) return
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        when (format) {
                            ExportFormat.HTML -> out.write(HtmlQuizExporter.build(quiz).toByteArray())
                            ExportFormat.PDF -> PdfQuizExporter.write(quiz, out)
                        }
                    } ?: error("Couldn't open the file for writing")
                }.isSuccess
            }
            Toast.makeText(
                context,
                if (ok) "Quiz saved" else "Couldn't save the quiz",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { viewModel.processDocument(context, it) } }

    val saveHtmlLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ExportFormat.HTML.mimeType)
    ) { uri -> writeExport(uri, ExportFormat.HTML) }
    val savePdfLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(ExportFormat.PDF.mimeType)
    ) { uri -> writeExport(uri, ExportFormat.PDF) }

    val screenKind = when (state) {
        is UiState.Success -> ScreenKind.QUIZ
        is UiState.ReadyToConfigure, is UiState.Generating -> ScreenKind.CONFIGURE
        else -> ScreenKind.HOME
    }

    // AnimatedContent only re-renders the ConfigureScreen/QuizScreen content when their data
    // actually changes, but during the exit half of a transition the outgoing screen is still
    // composed while `state` itself may have already moved on - so each screen keeps its own
    // "last known" snapshot to render from while it fades/slides out.
    var lastConfigure by remember { mutableStateOf<UiState.ReadyToConfigure?>(null) }
    var lastQuiz by remember { mutableStateOf<GeneratedQuiz?>(null) }
    var lastQuizNotice by remember { mutableStateOf<String?>(null) }
    if (state is UiState.ReadyToConfigure) lastConfigure = state
    if (state is UiState.Success) {
        lastQuiz = state.quiz
        lastQuizNotice = state.aiFailureReason?.let { reason ->
            if (reason == AI_STOPPED_REASON) {
                "You stopped AI generation, so these questions were generated offline " +
                    "(fill-in-the-blank style)."
            } else {
                "AI question generation didn't work, so these questions were generated offline " +
                    "instead (fill-in-the-blank style).\n\nReason: ${reason.take(300)}"
            }
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        AnimatedContent(
            targetState = screenKind,
            transitionSpec = {
                val forward = targetState.ordinal >= initialState.ordinal
                if (forward) {
                    (slideInHorizontally(tween(300)) { width -> width } + fadeIn(tween(300))) togetherWith
                        (slideOutHorizontally(tween(300)) { width -> -width } + fadeOut(tween(300)))
                } else {
                    (slideInHorizontally(tween(300)) { width -> -width } + fadeIn(tween(300))) togetherWith
                        (slideOutHorizontally(tween(300)) { width -> width } + fadeOut(tween(300)))
                }
            },
            label = "screen-transition"
        ) { kind ->
            when (kind) {
                ScreenKind.QUIZ -> lastQuiz?.let { quiz ->
                    QuizScreen(
                        quiz = quiz,
                        onBack = viewModel::reset,
                        onExport = { format ->
                            pendingExport = quiz
                            val baseName = quiz.sourceFileName.substringBeforeLast('.').ifBlank { "document" }
                            val fileName = "quiz_$baseName.${format.extension}"
                            when (format) {
                                ExportFormat.HTML -> saveHtmlLauncher.launch(fileName)
                                ExportFormat.PDF -> savePdfLauncher.launch(fileName)
                            }
                        },
                        notice = lastQuizNotice,
                        noticeActionLabel = "Try AI again",
                        onNoticeAction = { viewModel.regenerateLast(context) }
                    )
                }

                ScreenKind.CONFIGURE -> lastConfigure?.let { configure ->
                    Box {
                        ConfigureScreen(
                            fileName = configure.fileName,
                            isPdf = configure.isPdf,
                            totalUnits = configure.totalUnits,
                            chapters = configure.chapters,
                            initialMcqCount = viewModel.mcqCount,
                            initialShortAnswerCount = viewModel.shortAnswerCount,
                            onBack = viewModel::reset,
                            onGenerate = { selection, mcq, short ->
                                viewModel.mcqCount = mcq
                                viewModel.shortAnswerCount = short
                                viewModel.generateQuiz(context, selection, mcq, short)
                            }
                        )
                        // Read `state` directly (not a snapshot): the overlay should vanish as soon
                        // as generation ends, while the screen itself slides out.
                        val generating = state as? UiState.Generating
                        if (generating != null) {
                            LoadingOverlay(
                                title = if (AiSettings.fromBuild.isConfigured) {
                                    "Generating your quiz with AI"
                                } else {
                                    "Generating your quiz"
                                },
                                message = generating.message,
                                progress = generating.progress,
                                actionLabel = if (generating.canStopAi) "Stop - use offline questions" else null,
                                onAction = viewModel::stopAiGeneration
                            )
                        }
                    }
                }

                ScreenKind.HOME -> HomeScreen(
                    loadingMessage = (state as? UiState.Loading)?.message,
                    loadingProgress = (state as? UiState.Loading)?.progress,
                    onSkipLoading = if ((state as? UiState.Loading)?.canSkip == true) {
                        viewModel::skipChapterScan
                    } else null,
                    errorMessage = (state as? UiState.Error)?.message,
                    onPickFile = { openDocumentLauncher.launch(arrayOf(PDF_MIME, DOCX_MIME)) },
                    onDismissError = viewModel::reset
                )
            }
        }
    }
}
