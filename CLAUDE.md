# QuizForge - notes for Claude Code

Android app (Kotlin + Jetpack Compose, Material 3) that turns a PDF or .docx into MCQs and
short-answer questions. See README.md for the full user-facing description.

## How this project is built

- The owner does NOT build locally with Android Studio. Every build runs on GitHub Actions
  (`.github/workflows/build-apk.yml`), which uploads a debug APK as the `QuizForge-debug-apk`
  artifact. Workflow: edit -> commit -> push -> check the Actions run -> paste errors back.
- The workflow uses the runner's preinstalled Android SDK via `sdkmanager` directly. Do NOT
  switch back to `android-actions/setup-android@v3` - it broke the build before.
- `tesseract4android` comes from JitPack (repo declared in `settings.gradle.kts`), version 4.9.0.
- AGP 9.5.3 (built-in Kotlin, so the app module does not apply the Kotlin Android plugin),
  Kotlin 2.4.21, Gradle 9.9.3, compose-bom 2026.11.01, minSdk 26, compileSdk 37.2, targetSdk 37,
  Java/JVM target 17 (CI runs JDK 21).

## Architecture

- `extraction/` - PDF (PDFBox-Android), .docx (hand-rolled zip+XML reader), chapter detection,
  on-device OCR via Tesseract for scanned pages (chosen over ML Kit to avoid Play Services).
- `nlp/` - offline rule-based question generator. `QuestionFormatter.kt` avoids clause-clipped
  subjects and handles "means"/"refers to" with do-support.
- `ai/` - optional AI question mode, configured ONLY at build time (no Settings screen, by the
  owner's choice). `AiSettings.fromBuild` reads BuildConfig fields `AI_API_KEY` / `AI_BASE_URL` /
  `AI_MODEL`, filled in `app/build.gradle.kts` from env vars (GitHub secrets, passed in
  `build-apk.yml`) or Gradle properties. No key = AI off, fully offline. Generic OpenAI-compatible
  `/chat/completions` client (OkHttp + org.json); default Gemini base URL and model
  `gemini-3.5-flash-lite`. The WHOLE selection is covered: it is split into
  equal parts at paragraph breaks (<=60k chars each, max 40 parts, <=15 questions of each type per
  request) with questions spread evenly; the prompt asks for an EXACT count (models otherwise stop
  around 10 per reply); a part's shortfall is carried to later parts, then up to 4 top-up passes ask
  the parts with the fewest questions (failed ones first) for what is still missing, sending the
  questions already written from that part as "don't repeat" (duplicate stems are dropped); a pass
  adding <3 stops, two consecutive failed requests stop the run (keeping what was written),
  and requests are spaced >=4.5 s apart for free-tier per-minute limits. Any failure falls back to the offline
  generator and the quiz screen shows a notice with the error. `AI_MODEL` may be a comma-separated
  list: 408/429/5xx/network errors are tried 5x per model with backoff 3/6/12/24 s (Retry-After honoured,
  max 30 s), 404 skips to the next model, and a later chunk failing keeps earlier chunks' questions.
  Generation shows a `UiState.Generating` overlay on the Configure screen with a percentage
  (`AiProgress` callbacks; the ViewModel eases the bar while a request runs), a retry countdown,
  and a "Stop" button that cancels the OkHttp call (async `enqueue`, not blocking `execute`).
  The fallback notice on the quiz screen has "Try AI again" (`regenerateLast`).
  Never commit a key to the repo.
- `viewmodel/QuizViewModel.kt` - two-phase flow: read+detect, then select+generate.
- `ui/` - Home, Configure, Quiz screens; `QuizForgeApp.kt`
  animates between them with AnimatedContent. Theme: fixed indigo/teal/amber palette;
  `dynamicColor` defaults to false on purpose.

## Conventions

- INTERNET permission exists only for the opt-in AI mode; keep the README privacy section and
  the Home screen badge honest if that ever changes.
- Original launcher icon only - no third-party/university logos.
- Max 300 questions per type (`MAX_QUESTIONS_PER_TYPE`).
