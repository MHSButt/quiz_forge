package com.hassan.quizforge.util

import com.hassan.quizforge.model.GeneratedQuiz
import org.json.JSONArray
import org.json.JSONObject

/**
 * Writes a [GeneratedQuiz] as one self-contained HTML file that works as an interactive quiz in
 * any browser (phone or PC), with no internet needed: tap an option to check it, see why each
 * answer is right or wrong, try a question again, keep a score, and reveal short answers.
 *
 * All quiz text is inserted with textContent in the page's script (never as HTML), so text from
 * the document can't break or inject into the page.
 */
object HtmlQuizExporter {

    fun build(quiz: GeneratedQuiz): String {
        val data = JSONObject()
            .put("title", quiz.sourceFileName)
            .put("mcqs", JSONArray().apply {
                quiz.mcqs.forEach { q ->
                    put(JSONObject()
                        .put("q", q.stem)
                        .put("options", JSONArray(q.options))
                        .put("correct", q.correctIndex)
                        .put("reasons", JSONArray(q.options.indices.map { q.reasonFor(it) }))
                        .put("explanation", q.explanation)
                        .put("source", q.sourceSentence.trim()))
                }
            })
            .put("shorts", JSONArray().apply {
                quiz.shortAnswers.forEach { q ->
                    put(JSONObject().put("q", q.question).put("a", q.answer))
                }
            })

        // org.json already escapes "</" as "<\/", which keeps "</script>" in the text harmless;
        // the extra replaces are belt-and-braces for any JSON implementation that doesn't.
        val json = data.toString()
            .replace("</", "<\\/")
            .replace(" ", "\\u2028")
            .replace(" ", "\\u2029")

        return TEMPLATE
            .replace("__TITLE__", escapeHtml("Quiz - ${quiz.sourceFileName}"))
            .replace("__DATA__", json)
    }

    private fun escapeHtml(s: String) = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

    // No "$" anywhere in this template: it is a Kotlin raw string, where "$" would interpolate.
    private val TEMPLATE = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>__TITLE__</title>
<style>
  :root { --primary:#3f51b5; --ok:#2e7d32; --okbg:#e8f5e9; --bad:#c62828; --badbg:#ffebee;
          --bg:#f4f5fb; --card:#fff; --text:#1c1b1f; --muted:#5f6368; --opt:#eef0f7; }
  @media (prefers-color-scheme: dark) {
    :root { --primary:#9fa8da; --ok:#81c784; --okbg:#1b3320; --bad:#ef9a9a; --badbg:#3b1c1c;
            --bg:#121318; --card:#1e1f26; --text:#e4e1e6; --muted:#a8a9b4; --opt:#2a2c35; }
  }
  * { box-sizing:border-box; }
  body { margin:0; font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;
         background:var(--bg); color:var(--text); line-height:1.45; }
  header { background:var(--primary); color:#fff; padding:16px 20px; position:sticky; top:0; z-index:1; }
  @media (prefers-color-scheme: dark) { header { color:#121318; } }
  header h1 { margin:0; font-size:1.1rem; }
  header .sub { font-size:.85rem; opacity:.85; }
  main { max-width:760px; margin:0 auto; padding:12px 14px 40px; }
  .tabs { display:flex; gap:8px; margin:12px 0; }
  .tabs button { flex:1; padding:10px; border:0; border-radius:10px; background:var(--opt);
                 color:var(--text); font-weight:600; cursor:pointer; }
  .tabs button.active { background:var(--primary); color:#fff; }
  .score { font-weight:700; margin:6px 2px 12px; color:var(--muted); }
  .card { background:var(--card); border-radius:14px; padding:16px; margin-bottom:12px;
          box-shadow:0 1px 3px rgba(0,0,0,.08); }
  .qtext { font-weight:600; margin-bottom:10px; }
  .opt { display:flex; gap:10px; align-items:flex-start; width:100%; text-align:left; border:0;
         background:var(--opt); color:var(--text); padding:10px 12px; border-radius:10px;
         margin:5px 0; font:inherit; cursor:pointer; }
  .opt:disabled { cursor:default; }
  .opt .letter { font-weight:700; min-width:1.2em; }
  .opt.ok { background:var(--okbg); outline:2px solid var(--ok); }
  .opt.bad { background:var(--badbg); outline:2px solid var(--bad); }
  .result { font-weight:700; margin-top:8px; }
  .result.ok { color:var(--ok); } .result.bad { color:var(--bad); }
  .reason { border-left:3px solid var(--primary); padding-left:10px; margin-top:8px; font-size:.95rem; }
  .reason b { display:block; font-size:.8rem; }
  .reason.ok { border-color:var(--ok); } .reason.ok b { color:var(--ok); }
  .reason.bad { border-color:var(--bad); } .reason.bad b { color:var(--bad); }
  .reason.src span { font-style:italic; color:var(--muted); }
  .row { display:flex; justify-content:flex-end; gap:8px; margin-top:8px; }
  .btn { border:0; background:transparent; color:var(--primary); font-weight:700; padding:8px 10px;
         border-radius:8px; cursor:pointer; font:inherit; }
  .btn.fill { background:var(--primary); color:#fff; }
  textarea { width:100%; min-height:60px; border-radius:10px; border:1px solid var(--opt);
             background:var(--bg); color:var(--text); padding:8px; font:inherit; }
  .answer { background:var(--okbg); border-radius:10px; padding:10px; margin-top:8px; }
  .hidden { display:none; }
</style>
</head>
<body>
<header><h1>QuizForge quiz</h1><div class="sub" id="src"></div></header>
<main>
  <div class="tabs"><button id="tabM" class="active">MCQs</button><button id="tabS">Short answer</button></div>
  <section id="mcqs"><div class="score" id="score"></div><div id="mlist"></div>
    <div class="row"><button class="btn fill" id="resetAll">Start over</button></div></section>
  <section id="shorts" class="hidden"><div id="slist"></div></section>
</main>
<script>
const DATA = __DATA__;
const LETTERS = ["A","B","C","D","E","F"];
const picked = {};

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text !== undefined) e.textContent = text;
  return e;
}
function reason(cls, title, body) {
  const d = el("div", "reason " + cls);
  d.appendChild(el("b", "", title));
  d.appendChild(el("span", "", body));
  return d;
}
function updateScore() {
  const ids = Object.keys(picked);
  const right = ids.filter(function (i) { return picked[i] === DATA.mcqs[i].correct; }).length;
  document.getElementById("score").textContent =
    ids.length + " of " + DATA.mcqs.length + " answered  ·  Score " + right + "/" + ids.length;
}
function renderMcq(i) {
  const m = DATA.mcqs[i];
  const card = document.getElementById("mcq" + i);
  card.textContent = "";
  card.appendChild(el("div", "qtext", (i + 1) + ". " + m.q));
  const answered = picked[i] !== undefined;
  m.options.forEach(function (opt, j) {
    const b = el("button", "opt");
    b.appendChild(el("span", "letter", LETTERS[j] || String(j + 1)));
    b.appendChild(el("span", "", opt));
    if (answered) {
      b.disabled = true;
      if (j === m.correct) b.classList.add("ok");
      else if (j === picked[i]) b.classList.add("bad");
    } else {
      b.onclick = function () { picked[i] = j; renderMcq(i); updateScore(); };
    }
    card.appendChild(b);
  });
  if (!answered) return;
  const sel = picked[i];
  const ok = sel === m.correct;
  card.appendChild(el("div", "result " + (ok ? "ok" : "bad"),
    ok ? "Correct!" : "Not quite - the answer is " + LETTERS[m.correct] + "."));
  if (!ok && m.reasons[sel]) card.appendChild(reason("bad", "Why " + LETTERS[sel] + " is wrong", m.reasons[sel]));
  const why = m.reasons[m.correct] || m.explanation;
  if (why) card.appendChild(reason("ok", "Why " + LETTERS[m.correct] + " is correct", why));
  if (m.explanation && m.explanation !== why) card.appendChild(reason("", "Explanation", m.explanation));
  if (m.source) card.appendChild(reason("src", "From the text", m.source));
  const row = el("div", "row");
  const retry = el("button", "btn", "Try again");
  retry.onclick = function () { delete picked[i]; renderMcq(i); updateScore(); };
  row.appendChild(retry);
  card.appendChild(row);
}
function init() {
  document.getElementById("src").textContent = DATA.title;
  document.getElementById("tabM").textContent = "MCQs (" + DATA.mcqs.length + ")";
  document.getElementById("tabS").textContent = "Short answer (" + DATA.shorts.length + ")";
  const ml = document.getElementById("mlist");
  DATA.mcqs.forEach(function (_, i) {
    const c = el("div", "card"); c.id = "mcq" + i; ml.appendChild(c); renderMcq(i);
  });
  const sl = document.getElementById("slist");
  DATA.shorts.forEach(function (s, i) {
    const c = el("div", "card");
    c.appendChild(el("div", "qtext", (i + 1) + ". " + s.q));
    const t = el("textarea"); t.placeholder = "Type your answer (optional)"; c.appendChild(t);
    const ans = el("div", "answer hidden", s.a);
    const row = el("div", "row");
    const b = el("button", "btn", "Show answer");
    b.onclick = function () {
      const hidden = ans.classList.toggle("hidden");
      b.textContent = hidden ? "Show answer" : "Hide answer";
    };
    row.appendChild(b); c.appendChild(row); c.appendChild(ans);
    sl.appendChild(c);
  });
  updateScore();
  const tabM = document.getElementById("tabM"), tabS = document.getElementById("tabS");
  tabM.onclick = function () { tabM.classList.add("active"); tabS.classList.remove("active");
    document.getElementById("mcqs").classList.remove("hidden"); document.getElementById("shorts").classList.add("hidden"); };
  tabS.onclick = function () { tabS.classList.add("active"); tabM.classList.remove("active");
    document.getElementById("shorts").classList.remove("hidden"); document.getElementById("mcqs").classList.add("hidden"); };
  document.getElementById("resetAll").onclick = function () {
    Object.keys(picked).forEach(function (k) { delete picked[k]; });
    DATA.mcqs.forEach(function (_, i) { renderMcq(i); });
    updateScore(); window.scrollTo(0, 0);
  };
}
init();
</script>
</body>
</html>
""".trimIndent()
}
