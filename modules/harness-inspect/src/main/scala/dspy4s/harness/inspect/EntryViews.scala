package dspy4s.harness.inspect

import dspy4s.harness.host.{SessionFile, jobName, jobStatusOf, jobStatusWords}
import dspy4s.harness.kernel.{DerivationName, EffectResult, Entry, Logged, PromptField, SessionId, Source, Taint}
import dspy4s.harness.kernel.{EffectId, ModelChoice, OverflowLesson, grouped, limitLines, modeWords, sandboxLines}
import zio.blocks.schema.json.Json

import Html.escape

/** The three views of a journal row (docs/code-harness/OBSERVABILITY.md, 5.3): the Scala value, the JSON of the file,
  * and a formatted card. Each text of a view goes through `Html.escape` before it goes into a page.
  */
object EntryViews:

  /** The Scala view: the entry of the decoded row, or the error of its decode. The bar of the row (`html`) shows its
    * `seq` and each field of its meta, so the view leaves them out.
    */
  def scala(row: SessionFile.Row): String =
    row.logged.fold(error => s"The row ${row.seq} does not decode: $error", logged => ScalaText.of(logged.entry))

  /** The JSON view: the `entry` field of the row as it is in the file, with indents. The bar of the row shows its `seq`
    * and its meta, as for the Scala view. A row that does not decode shows its whole text, so its meta stays in view,
    * and a text that is not JSON stays as it is.
    */
  def json(row: SessionFile.Row): String = jsonOf(row).fold(row.text)(JsonText.pretty)

  /** The JSON value of the view of `row` (`json`), or none for a text that is not JSON. The value comes from the text
    * of the file and not from a new encode of the decoded row, so the view keeps what the file has.
    */
  private def jsonOf(row: SessionFile.Row): Option[Json] =
    Json.parse(row.text).toOption.map { whole =>
      if row.logged.isLeft then whole
      else whole.fields.collectFirst { case ("entry", value) => value }.getOrElse(whole)
    }

  /** The depth of an entry in the tree of a session: 0 for the parts of a session and of a turn, 1 for a step and for
    * the entries that can come at any place, and 2 for the parts of a step.
    */
  def depth(entry: Entry): Int =
    entry match
      case Entry.Activated(_, _) | Entry.Input(_, _, _, _) | Entry.TurnStarted | Entry.TurnEnded(_) | Entry.Ended(
            _,
            _
          ) |
          Entry.Releasing(_) | Entry.Released(_) => 0
      case Entry.StepStarted(_) | Entry.StopRequested(_) | Entry.JobsStopRequested(_, _) | Entry.Granted(_, _, _) |
          Entry.ScopeRecorded(_, _) | Entry.ModelChanged(_) | Entry.StrategyChanged(_) | Entry.JobEnded(_, _) |
          Entry.GoalChanged(_) |
          Entry.GoalLoopStarted(_) | Entry.GoalChecked(_) | Entry.GoalLoopEnded(_) | Entry.ReasoningProved(_) => 1
      case Entry.Acted(_, _, _) | Entry.EffectStarted(_, _, _) | Entry.EffectDone(_, _) | Entry.Observed(_, _, _) |
          Entry.DerivedRead(_, _, _) | Entry.PromptRecorded(_) => 2
      case Entry.Unparsed(_, _) | Entry.Overflowed(_) | Entry.Counted(_) => 2

  /** The card of an entry. The `match` covers each case of `Entry`, so a new case does not compile until it has a card.
    */
  def card(logged: Logged): String =
    logged.entry match
      case Entry.Activated(versions, config) =>
        val guard =
          if config.guard.rules.isEmpty then "none, so each call runs"
          else config.guard.rules.map(rule => s"${rule.verdict}: ${ScalaText.line(rule.rule)}").mkString("; ")
        // The limits and the sandbox are the facts of the host of this activation, as `/config` shows them.
        val host = config.host.fold(note("This activation recorded no limits and no sandbox."))(host =>
          "<h3>Limits</h3>" + facts(limitLines(host.limits)*) + "<h3>Sandbox</h3>" +
            facts(sandboxLines(host.sandbox, "")*)
        )
        facts(
          "model"     -> config.model.fullName,
          "kind"      -> config.kind.toString,
          "steps"     -> config.steps.toString,
          "strategy"  -> config.strategy.toString,
          "owner"     -> ScalaText.line(config.owner),
          "scope"     -> ScalaText.line(config.scope),
          "goal"      -> config.goal.getOrElse("none"),
          "mode"      -> modeWords(config.mode),
          "ceiling"   -> modeWords(config.ceiling),
          "guard"     -> guard,
          "compiler"  -> versions.compiler,
          "guest API" -> versions.guestApi
        ) + host + folded("The preamble", Highlight.sourceHtml(config.preamble))
      case Entry.Input(request, text, values, _) => paragraph(text) +
          (if values.isEmpty then "" else facts(values.toVector.map((k, v) => k -> v.print)*)) +
          note(s"request ${request.value}")
      case Entry.TurnStarted                  => "<h2>Turn</h2>"
      case Entry.StepStarted(step)            => s"<h2>Step ${step + 1}</h2>"
      case Entry.Acted(reasoning, text, code) =>
        (if reasoning.trim.isEmpty then "" else folded("Reasoning", escape(reasoning))) + paragraph(text) +
          code.fold("")(c => s"<pre><code>${Highlight.sourceHtml(c)}</code></pre>")
      case Entry.EffectStarted(id, op, args) =>
        s"<p><code>${escape(op)}</code> <code>${escape(args.print)}</code></p>" + note(s"call ${id.cell}.${id.n}")
      case Entry.EffectDone(id, result) =>
        val shown = result match
          case EffectResult.Value(_, rendered)  => s"<pre>${escape(rendered)}</pre>"
          case EffectResult.Error(message)      => s"""<p class="error">${escape(message)}</p>"""
          case EffectResult.NeedsApproval(rule) => paragraph(s"The call needs an approval: ${ScalaText.line(rule)}")
          case EffectResult.Unknown             => paragraph("Unknown: a stop left the call open.")
        shown + note(s"call ${id.cell}.${id.n}")
      case Entry.Observed(output, outcome, writes) => paragraph(outcome.words) + s"<pre>${escape(output)}</pre>" +
          (if writes.isEmpty then "" else note(s"store: ${writes.keys.toVector.sorted.mkString(", ")}"))
      case Entry.StopRequested(reason)            => paragraph(s"A stop: $reason")
      case Entry.JobsStopRequested(which, reason) => paragraph(s"A stop of jobs ${ScalaText.line(which)}: $reason")
      case Entry.Granted(request, rule, lifetime) => paragraph(s"Granted ${ScalaText.line(rule)} ${lifetime.words}") +
          note(s"request ${request.value}")
      case Entry.ScopeRecorded(head, clean) =>
        paragraph(s"The scope is at $head, ${if clean then "with no change" else "with changes"}.")
      case Entry.ModelChanged(model) => paragraph("The model of the session changed. The next step uses it.") +
          facts(("model" -> model.fullName) +: model.options.toVector.sortBy(_._1).map((k, v) => k -> v.print)*)
      case Entry.StrategyChanged(strategy) =>
        paragraph("The context strategy of the session changed. The next step uses it.") +
          facts("strategy" -> ConfigFields.strategyLabel(strategy))
      case Entry.Releasing(plan) => "<p>The release plan:</p><ul>" +
          plan.map(item => s"<li>${escape(ScalaText.line(item))}</li>").mkString + "</ul>"
      case Entry.Released(step)         => paragraph(ScalaText.line(step))
      case Entry.TurnEnded(outcome)     => paragraph(outcome.report)
      case Entry.Ended(outcome, reason) => paragraph(outcome.report(reason))
      case Entry.JobEnded(job, end)     => paragraph(s"The job ${jobName(job)} ${jobStatusWords(jobStatusOf(end))}.")
      case Entry.GoalChanged(goal)      => paragraph(s"The goal of the session: $goal")
      case Entry.GoalLoopStarted(limit) => paragraph(s"A goal loop starts, with at most $limit turns with no person.")
      case Entry.GoalChecked(check)     =>
        val blocker = if check.blocker.isEmpty then "" else s" The blocker: ${check.blocker}"
        paragraph(s"The goal check: ${if check.met then "met" else "not met"}. ${check.reason}$blocker") +
          note(if check.same then "the same blocker as the last check" else "")
      case Entry.GoalLoopEnded(why)                   => paragraph(why.report)
      case Entry.DerivedRead(derivation, build, refs) =>
        paragraph(s"The step reads ${readWords(derivation)} up to the build number $build.") +
          refs.fold("") { nodes =>
            if nodes.isEmpty then paragraph("The policy context has no memory nodes.")
            else facts("Memory nodes" -> nodes.mkString(", "))
          }
      case Entry.PromptRecorded(fields) => fields.map(recordCard).mkString
      case Entry.ReasoningProved(proof) => paragraph(proof.words) +
          facts("model" -> proof.fullName, "sign" -> proof.sign.words, "file" -> proof.file)
      case Entry.Unparsed(error, start) => paragraph(s"$UnparsedWords, so no cell ran.") +
          s"""<p class="error">${escape(error)}</p>""" + (if start.isEmpty then "" else s"<pre>${escape(start)}</pre>")
      // The record of an overflow error of a policy call (CODE_HARNESS_CONTEXT.md, 8.1, rule 8): its words, its facts,
      // and the start of the text of the error, which is the only proof for an error with no counts. The fact "refused
      // request" gives the size of the refused request when the measure of the call saw it (the decision of
      // 2026-12-10).
      case Entry.Overflowed(o) => paragraph(o.words) +
          facts(
            "model"  -> o.model,
            "counts" -> o.counts.fold("none in the error") { c =>
              s"the request had ${grouped(c.requested)} tokens, and the window has ${grouped(c.window)}"
            },
            "refused request" -> refusedWords(o.learned),
            "learned"         -> o.learned.words,
            "result"          -> o.result.words
          ) + s"""<p class="error">${escape(o.error)}</p>"""
      // The record of the count of a policy call (CODE_HARNESS_CONTEXT.md, 8.5, invariant I5): the tokens of the request,
      // the estimate of the tail for it, and the part of the estimate that came from the counts of its pieces.
      case Entry.Counted(c) => paragraph(c.words) +
          facts(
            "model"           -> c.model,
            "tokens"          -> grouped(c.tokens),
            "estimate"        -> grouped(c.estimate),
            "from the counts" -> grouped(c.known)
          )

  /** The size of the refused request of an overflow, as the lesson `learned` has it. */
  private def refusedWords(learned: OverflowLesson): String =
    learned match
      case OverflowLesson.WindowAndRatio(counts, chars, _, _) =>
        s"${grouped(chars)} characters for ${grouped(counts.requested)} requested tokens"
      case OverflowLesson.ContextWindow(_, _) => "the measure of the call did not see it"
      case OverflowLesson.Part(_)             => "the error has no counts, so the ratio is not known"

  /** The words of a reply that did not parse (docs/code-harness/CODE_HARNESS_DESIGN.md, 9). The card, the line, the
    * MODEL row and the list of the steps use them.
    */
  private[inspect] val UnparsedWords = "The reply did not follow the field format"

  /** The head of the lines of the Entries view (5.2, L34): the name of each column. */
  val Head: String =
    """<div class="line cols"><span></span><span class="seq">Seq</span><span class="time">Time</span>""" +
      """<span class="gap">Gap</span><span class="src">Source</span><span class="kind">Kind</span>""" +
      """<span class="sum">Summary</span><span></span></div>"""

  /** The lines of `rows` (L34), each with the gap from the row before it. `before` is the time of the row before the
    * first one, when the caller has it. The line of a `TurnStarted` with its turn in `turns` is the band of the turn
    * (L35), with the time of a turn that runs up to `now`.
    */
  def lines(
      rows  : Vector[SessionFile.Row],
      before: Option[Long]    = None,
      turns : Map[Long, Turn] = Map.empty,
      now   : Long            = 0L
  ): Vector[String] =
    val times = before +: rows.map(_.logged.toOption.map(_.meta.atMillis))
    rows.zip(times).map((row, prior) => html(row, prior, turns.get(row.seq), now))

  /** The HTML of a row (5.2, L34): one line with its `seq`, its time, the gap from `before`, its source, its kind, its
    * summary and its marks, and its three views behind a click. The `seq` links to the row, so the address of the
    * Entries view with `#e{seq}` opens it. A row that does not decode has the kind `Undecoded`, and its card holds the
    * error. The line of a `TurnStarted` with its `turn` is the band of the turn (L35), and the class `running` marks a
    * turn with no end, so the follow asks for its band again.
    */
  def html(row: SessionFile.Row, before: Option[Long] = None, turn: Option[Turn] = None, now: Long = 0L): String =
    val (kind, depthOf, classes, cells, shown) = row.logged match
      case Right(logged) =>
        val source  = logged.meta.source.productPrefix
        val outside = logged.meta.taint == Taint.External
        val band    = turn.filter(_ => logged.entry == Entry.TurnStarted)
        val marks   = s"src-$source" + (if outside then " taint-external" else "") +
          (if band.exists(_.end.isEmpty) then " running" else "")
        val at    = logged.meta.atMillis
        val cells = s"""<span class="time">${Html.time(at)}</span>${gap(before.map(at - _))}""" +
          s"""<span class="src">${escape(source)}</span><span class="kind">${logged.entry.productPrefix}</span>""" +
          s"""<span class="sum">${band.fold(summary(logged.entry))(bandOf(_, now))}</span>""" +
          s"""<span class="marks">${sender(logged.meta.source)}""" +
          (if outside then """<span class="taint">external</span>""" else "")
        (logged.entry.productPrefix, depth(logged.entry), marks, cells, card(logged))
      case Left(error) =>
        val said  = s"The row does not decode: $error"
        val cells = """<span class="time"></span><span class="gap"></span><span class="src"></span>""" +
          s"""<span class="kind">Undecoded</span><span class="sum">${text(said)}</span><span class="marks">"""
        ("Undecoded", 0, "", cells, s"""<p class="error">${escape(said)}</p>""")
    val views = """<span class="views"><button data-v="card">card</button><button data-v="scala">scala</button>""" +
      """<button data-v="json">json</button></span>"""
    s"""<details class="row entry kind-$kind depth-$depthOf $classes" id="e${row.seq}" data-seq="${row.seq}">""" +
      s"""<summary class="line"><a class="seq" href="#e${row.seq}">#${row.seq}</a>$cells""" +
      (if row.required then "" else """<span class="note">not required</span>""") + "</span></summary>" +
      s"""<div class="body">$views<div class="v v-card">$shown</div>""" +
      s"""<pre class="v v-scala">${row.logged.fold(
          _ => escape(scala(row)),
          _ => Highlight.html(Highlight.scala(scala(row)))
        )}</pre>""" +
      s"""<pre class="v v-json">${jsonOf(row).fold(escape(row.text))(value =>
          Highlight.html(Highlight.json(JsonText.pretty(value)))
        )}</pre></div></details>"""

  /** The summary of the band of `turn` (L35): the mark of its end, the first line of its message, and its numbers in
    * words, as the trajectory gives them. The style puts `Turn` and the number of the turn on the page before it. Only
    * the folded view shows the message (`said`), because the flat view has the line of the `Input` right above.
    */
  def bandOf(turn: Turn, now: Long): String =
    val said = turn.message.fold("")(m => s"""<span class="said">${markdown(Story.messageText(m))} · </span>""")
    Story.mark(turn) + said + escape(Story.facts(turn, now))

  /** The cell of the gap from the row before (L34): empty for the first row, and marked `slow` from one second. */
  private def gap(millis: Option[Long]): String =
    millis.fold("""<span class="gap"></span>""") { ms =>
      s"""<span class="gap${if ms >= 1_000L then " slow" else ""}">${Story.duration(ms)}</span>"""
    }

  /** The most characters of the summary of a line. A narrow window cuts it more. */
  private val Cut = 200

  /** The summary of an entry on its line (L34), as HTML: its main fact, on one line. The text of the person and the
    * text of the model have their inline Markdown. The `match` covers each case of `Entry`, as for the card.
    */
  def summary(entry: Entry): String =
    entry match
      case Entry.Activated(_, config) =>
        text(s"${modelWords(config.model)} · ${config.kind} · ${config.strategy} · ${config.steps} steps a turn")
      case Entry.Input(_, said, _, _) => markdown(said)
      case Entry.TurnStarted          => ""
      case Entry.StepStarted(step)    => text(s"Step ${step + 1}")
      case Entry.Acted(_, said, code) => markdown(said) + code.fold("")(c =>
          s""" <span class="note">· ${escape(Story.plural(c.linesIterator.size.toLong, "line"))} of code</span>"""
        )
      case Entry.EffectStarted(id, op, args)  => call(id) + text(op + argsWords(args))
      case Entry.EffectDone(id, result)       => call(id) + text(resultWords(result))
      case Entry.Observed(output, outcome, _) => text(outcome.words) +
          (if output.trim.isEmpty then "" else " · " + text(output))
      case Entry.StopRequested(reason)            => text(reason)
      case Entry.JobsStopRequested(which, reason) => text(s"${ScalaText.line(which)} · $reason")
      case Entry.Granted(_, rule, lifetime)       => text(s"${ScalaText.line(rule)} ${lifetime.words}")
      case Entry.ScopeRecorded(sha, clean)        =>
        text(s"git head ${sha.take(12)} · ${if clean then "no change" else "with changes"}")
      case Entry.ModelChanged(model)                  => text(modelWords(model))
      case Entry.StrategyChanged(strategy)            => text(ConfigFields.strategyLabel(strategy))
      case Entry.Releasing(plan)                      => text(Story.plural(plan.size.toLong, "step"))
      case Entry.Released(step)                       => text(ScalaText.line(step))
      case Entry.TurnEnded(outcome)                   => text(outcome.report)
      case Entry.Ended(outcome, reason)               => text(outcome.report(reason))
      case Entry.JobEnded(job, end)                   => text(s"${jobName(job)} ${jobStatusWords(jobStatusOf(end))}")
      case Entry.GoalChanged(goal)                    => text(goal)
      case Entry.GoalLoopStarted(limit)               => text(s"at most $limit turns with no person")
      case Entry.GoalChecked(check)                   => text(s"${if check.met then "met" else "not met"} · ${check.reason}")
      case Entry.GoalLoopEnded(why)                   => text(why.report)
      case Entry.DerivedRead(derivation, build, refs) =>
        val nodes = refs.fold("")(ids => s" · ${Story.plural(ids.size.toLong, "memory node")}")
        text(s"${readWords(derivation)}, build $build$nodes")
      case Entry.PromptRecorded(fields) => text(fields.map(recordWords).mkString("; "))
      case Entry.ReasoningProved(proof) => text(proof.words)
      case Entry.Unparsed(error, _)     => text(s"$UnparsedWords · $error")
      case Entry.Overflowed(o)          => text(o.words)
      case Entry.Counted(c)             => text(c.words)

  /** The words of a call on its line, before the text that the line cuts. */
  private def call(id: EffectId): String = escape(s"call ${id.cell}.${id.n} · ")

  /** The arguments of a call, or nothing for `Json.Null`. */
  private def argsWords(args: Json): String =
    args match
      case Json.Null => ""
      case other     => s" ${other.print}"

  /** The result of a call in words. */
  private def resultWords(result: EffectResult): String =
    result match
      case EffectResult.Value(_, rendered)  => rendered
      case EffectResult.Error(message)      => s"error: $message"
      case EffectResult.NeedsApproval(rule) => s"needs an approval: ${ScalaText.line(rule)}"
      case EffectResult.Unknown             => "unknown: a stop left the call open"

  /** A text on its line: its first line, escaped (`head`). */
  private def text(words: String): String = escape(head(words))

  /** The first line of `text` that is not blank, cut at `Cut` characters, with the count of the lines of a text with
    * more than one line.
    */
  private def head(text: String): String =
    val all   = text.linesIterator.toVector
    val first = all.map(_.trim).find(_.nonEmpty).getOrElse("")
    val cut   = if first.length > Cut then first.take(Cut) + "…" else first
    if all.size > 1 then s"$cut (${Story.plural(all.size.toLong, "line")})" else cut

  /** A text of the person or of the model on its line: its first line with its inline Markdown, and the count of its
    * lines.
    */
  private def markdown(text: String): String =
    val all   = text.linesIterator.toVector
    val first = all.map(_.trim).find(_.nonEmpty).getOrElse("")
    val cut   = if first.length > Cut then first.take(Cut) + "…" else first
    Markdown.inline(cut) + (if all.size > 1 then escape(s" (${Story.plural(all.size.toLong, "line")})") else "")

  /** A model and its options in words: `gpt-6 · effort high`. */
  private[inspect] def modelWords(choice: ModelChoice): String =
    (choice.fullName +: choice.options.toVector.sortBy(_._1).map {
      case ("reasoning_effort", value) => s"effort ${Prompt.words(value)}"
      case (name, value)               => s"$name ${Prompt.words(value)}"
    }).mkString(" · ")

  /** The fields of a source with fields, for the bar: the session of a child, and the session and the call of a parent,
    * with a link to the page of the session.
    */
  private def sender(source: Source): String =
    def link(session: SessionId) = s"""<a href="/s/${escape(session.value)}">${escape(session.value)}</a>"""
    source match
      case Source.Child(session)          => s"""<span class="src-of">${link(session)}</span>"""
      case Source.Parent(session, effect) =>
        s"""<span class="src-of">${link(session)} call ${effect.cell}.${effect.n}</span>"""
      case _ => ""

  private def paragraph(text: String): String = s"<p>${escape(text)}</p>"

  /** The words of the derived data of a `DerivedRead` (7.2, choice 3). */
  /** The words of a recorded field on its line: its name, its parts and its size (docs/code-harness/PROMPT_PARTS.md).
    */
  private def recordWords(field: PromptField): String =
    s"${field.name} · ${Story.plural(field.parts.size.toLong, "part")} · " +
      Story.plural(field.text.length.toLong, "character")

  /** The card of a recorded field: its words, and each part with its labels and its size. */
  private def recordCard(field: PromptField): String =
    val parts = field.texts.map { (path, text) =>
      s"<li><code>${escape(path.mkString(" / "))}</code> · ${escape(Story.plural(text.length.toLong, "character"))}</li>"
    }
    paragraph(s"The policy call sends the field ${recordWords(field)}.") +
      (if parts.isEmpty then "" else parts.mkString("<ul>", "", "</ul>"))

  private def readWords(derivation: DerivationName): String =
    derivation match
      case DerivationName.Memory  => "the lines of the memory"
      case DerivationName.Summary => "the summaries of the prefix summary"

  private def note(text: String): String = s"""<p class="note">${escape(text)}</p>"""

  /** A folded block with the title `title` and the HTML `html`, which the caller escapes or colors. */
  private def folded(title: String, html: String): String =
    s"<details><summary>${escape(title)}</summary><pre>$html</pre></details>"

  private def facts(pairs: (String, String)*): String =
    pairs.map((k, v) => s"<dt>${escape(k)}</dt><dd>${escape(v)}</dd>").mkString("<dl>", "", "</dl>")
