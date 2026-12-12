package dspy4s.harness.cli

import dspy4s.harness.guest.Scope
import dspy4s.harness.host.{Activity, ContextUse, MemoryUse, jobName, modeName}
import dspy4s.harness.kernel.*
import dspy4s.harness.{Draft, textPrefix, textSuffix}
import zio.blocks.schema.json.Json

/** The tone of a part of a row of the screen. The console gives each tone a color, or no color with `NO_COLOR`. `Code`
  * is the tone of the inline code of the Markdown of the model (CLI_SCREEN.md, 15).
  */
enum Tone derives CanEqual:
  case Plain, Dim, Accent, Good, Bad, Warn, Code, Input, InputMark

/** A mark of the style of a span, apart from its tone: the styles of the Markdown of the model (CLI_SCREEN.md, 15). The
  * console gives each mark an attribute of the terminal, also with `NO_COLOR`.
  */
enum Mark derives CanEqual:
  case Bold, Italic, Underline, Strike

/** A part of a row, with one tone and its marks. Its text has no control character. */
final case class Span(text: String, tone: Tone, marks: Set[Mark] = Set.empty) derives CanEqual

/** One row of the screen (CLI_SCREEN.md). */
final case class Row(spans: Vector[Span]) derives CanEqual:

  /** The text of the row, with no tone. */
  def plain: String = spans.map(_.text).mkString

object Row:

  /** A row of one span. */
  def of(text: String, tone: Tone = Tone.Plain): Row = Row(Vector(Span(text, tone)))

/** The glyphs of the screen: the Unicode set, and an ASCII set for a terminal with no Unicode (CLI_SCREEN.md, 9.1). */
final case class Glyphs(
    open   : String,
    closed : String,
    ok     : String,
    fail   : String,
    stop   : String,
    warn   : String,
    dot    : String,
    bar    : String,
    more   : String,
    reply  : String,
    arrow  : String,
    prompt : String,
    rule   : String,
    bullet : String,
    cross  : String,
    spinner: Vector[String]
) derives CanEqual

object Glyphs:
  val unicode: Glyphs = Glyphs(
    "▾",
    "▸",
    "✓",
    "✗",
    "■",
    "⚠",
    "·",
    "│",
    "…",
    "●",
    "↳",
    "›",
    "─",
    "•",
    "┼",
    Vector("⠋", "⠙", "⠹", "⠸", "⠼", "⠴", "⠦", "⠧", "⠇", "⠏")
  )
  val ascii: Glyphs =
    Glyphs("v", ">", "+", "x", "#", "!", "-", "|", "...", "*", "->", ">", "-", "-", "+", Vector("|", "/", "-", "\\"))

/** How much a finished cell shows: its summary line, or each part of it. Ctrl-O switches it. */
enum Detail derives CanEqual:
  case Compact, Full

/** How the screen shows the texts: the detail of a cell, the view of the reasoning, the glyphs, and the width of the
  * rows of the Markdown of the model in columns (CLI_SCREEN.md, 15). The console gives the width, and `Int.MaxValue`
  * wraps no row.
  */
final case class Look(detail: Detail, reasoning: ReasoningView, glyphs: Glyphs, width: Int = Int.MaxValue)
    derives CanEqual

/** A call of the guest API in a cell: its id, op and arguments, the time of its start, and its result with the time of
  * its end.
  */
final case class CallView(id: EffectId, op: String, args: Json, startMillis: Long, end: Option[(EffectResult, Long)])
    derives CanEqual

/** The end of a cell: its output, its outcome and its time. */
final case class CellEnd(output: String, outcome: CellOutcome, atMillis: Long) derives CanEqual

/** A cell: its id (the `seq` of its `Acted` entry), its code, the time of its start, its calls and its end. */
final case class CellView(id: Long, code: String, startMillis: Long, calls: Vector[CallView], end: Option[CellEnd])
    derives CanEqual

/** A reply of the model that did not parse (CODE_HARNESS_DESIGN.md, 9): the parse error and the start of the reply. */
final case class UnparsedView(error: String, start: String) derives CanEqual

/** A step of a turn: its number from 0, the time of its start, the reasoning and the text of the model, whether the
  * model answered, its cell, the calls that asked for an approval with the `seq` of each one, whether the history has
  * it, and the reply of the model when it did not parse.
  */
final case class StepView(
    step       : Int,
    startMillis: Long,
    reasoning  : String,
    text       : String,
    acted      : Boolean,
    cell       : Option[CellView],
    asked      : Vector[(Long, GuardRule)],
    printed    : Boolean,
    unparsed   : Option[UnparsedView]
) derives CanEqual

/** The turn that runs: the time of its start, its steps, and whether a stop came. */
final case class TurnView(startMillis: Long, steps: Vector[StepView], stopping: Boolean) derives CanEqual

/** What the live block shows: its rows, whether a turn is open, and the title of the window. */
final case class Live(rows: Vector[Row], busy: Boolean, title: String) derives CanEqual

/** The model of the screen of a session (CLI_SCREEN.md): the turn that runs, each cell for `/show`, and whether the
  * next output needs a blank row after the user's message.
  */
final case class Screen(turn: Option[TurnView], cells: Map[Long, CellView], inputGapPending: Boolean) derives CanEqual

object Screen:

  val empty: Screen = Screen(None, Map.empty, inputGapPending = false)

  /** The most lines of the code of an open cell in the compact live block. */
  private val CodeLines = 8

  /** The most lines of the result of a call, and of the output of a cell, in the full detail of a cell. */
  private val ResultLines = 3
  private val OutputLines = 20

  /** The most lines of a draft in the live block (CLI_SCREEN.md, 13): of its reasoning in the views `short` and `full`,
    * and of its text.
    */
  private val DraftShort = 3
  private val DraftFull  = 12
  private val DraftText  = 16

  /** The most characters of a command, or of another argument, on the line of a call. */
  private val ArgChars = 80

  /** The time of each frame of the spinner. */
  private val FrameMillis = 125L

  /** The note of `SandboxedShell` at the end of the output of a command whose exit code is not 0. */
  private val ExitCode = """\[exit code (-?\d+)\]""".r

  /** The last line of the text of the compiler for a type error, for example `1 error found` or `2 errors found`. */
  private val ErrorsFound = """(\d+) errors? found""".r

  /** The look of `of`: it prints no row, so only the model counts. */
  private val Quiet = Look(Detail.Compact, ReasoningView.Off, Glyphs.ascii)

  /** The screen after each entry of `log`, with no row for the history. */
  def of(log: Vector[Logged]): Screen = log.foldLeft(empty)((screen, logged) => after(screen, logged, Quiet)._1)

  /** The screen after `logged`, and the rows that go into the history. */
  def after(screen: Screen, logged: Logged, look: Look): (Screen, Vector[Row]) =
    val (next, rows) = advance(screen, logged, look)
    if next.inputGapPending && rows.nonEmpty then (next.copy(inputGapPending = false), withInputGap(rows))
    else (next, rows)

  private def withInputGap(rows: Vector[Row]): Vector[Row] =
    if rows.headOption.exists(row => !row.plain.isBlank) then Row.of("") +: rows else rows

  private def advance(screen: Screen, logged: Logged, look: Look): (Screen, Vector[Row]) =
    val g  = look.glyphs
    val at = logged.meta.atMillis
    logged.entry match
      case Entry.TurnStarted    => (screen.copy(turn = Some(TurnView(at, Vector.empty, stopping = false))), Vector.empty)
      case Entry.StepStarted(n) =>
        val (flushed, rows) = flush(screen, look)
        val step            = StepView(n, at, "", "", acted = false, None, Vector.empty, printed = false, None)
        (flushed.withTurn(t => t.copy(steps = t.steps :+ step)), rows)
      case Entry.Acted(reasoning, text, code) =>
        val cell  = code.map(c => CellView(logged.seq, c, at, Vector.empty, None))
        val acted = screen.withStep(_.copy(reasoning = reasoning, text = text, acted = true, cell = cell))
        val kept  = cell.fold(acted)(c => acted.copy(cells = acted.cells.updated(c.id, c)))
        // A step with no code is the reply, so it goes into the history at once.
        if code.isEmpty then flush(kept, look) else (kept, Vector.empty)
      // A reply that did not parse is a step with no cell, so it goes into the history at once (CLI_SCREEN.md, 3).
      case Entry.Unparsed(error, start) =>
        flush(screen.withStep(_.copy(acted = true, unparsed = Some(UnparsedView(error, start)))), look)
      case Entry.EffectStarted(id, op, args) =>
        (screen.withCell(c => c.copy(calls = c.calls :+ CallView(id, op, args, at, None))), Vector.empty)
      case Entry.EffectDone(id, result) =>
        val ended = screen.withCell(c => c.copy(calls = endCall(c.calls, id, (result, at))))
        result match
          case EffectResult.NeedsApproval(rule) =>
            (ended.withStep(s => s.copy(asked = s.asked :+ (logged.seq -> rule))), Vector.empty)
          case _ => (ended, Vector.empty)
      case Entry.Observed(output, outcome, _) =>
        flush(screen.withCell(_.copy(end = Some(CellEnd(output, outcome, at)))), look)
      case Entry.StopRequested(_)   => (screen.withTurn(_.copy(stopping = true)), Vector.empty)
      case Entry.TurnEnded(outcome) =>
        val (flushed, rows) = flush(screen, look)
        (flushed.copy(turn = None), rows ++ endRows(flushed.turn, outcome, at, look))
      case Entry.Input(_, _, _, Source.User) =>
        val notice = Row.of(s"  ${g.arrow} The next step reads your message.", Tone.Dim)
        (screen.copy(inputGapPending = true), if screen.turn.isDefined then Vector(notice) else Vector.empty)
      case Entry.Input(_, text, _, sender) =>
        // A message of the harness, as at the end of a job, speaks for itself. Another sender shows its name.
        val from = if sender == Source.Harness then "" else s"[${sourceWords(sender)}] "
        (screen, marked(g.reply, Tone.Accent, from + text))
      case Entry.JobsStopRequested(which, reason) => (
          screen,
          Vector(Row(Vector(
            Span(s"  ${g.stop} ", Tone.Warn),
            Span(printable(s"${jobsWords(which)}: $reason."), Tone.Plain)
          )))
        )
      case Entry.Granted(_, rule, lifetime) => (
          screen,
          Vector(Row(Vector(
            Span(s"  ${g.ok} ", Tone.Good),
            Span(printable(s"Allowed ${lifetime.words}: ${callText(rule)}."), Tone.Plain)
          )))
        )
      case Entry.ModelChanged(model) =>
        (screen, Vector(Row.of(s"  ${g.arrow} ${printable(changedText(model))}", Tone.Dim)))
      case Entry.GoalChanged(goal) =>
        (screen, Vector(Row.of(s"  ${g.arrow} ${printable(s"The goal of the session: $goal")}", Tone.Dim)))
      case Entry.StrategyChanged(name) =>
        (screen, Vector(Row.of(s"  ${g.arrow} ${printable(strategyChangedText(name))}", Tone.Dim)))
      case Entry.GoalLoopStarted(limit) =>
        (screen, Vector(Row.of(s"  ${g.arrow} ${printable(loopStartText(limit))}", Tone.Dim)))
      case Entry.GoalLoopEnded(why)     => (screen, marked(g.reply, Tone.Accent, why.report))
      case Entry.Ended(outcome, reason) => (screen, marked(g.reply, Tone.Accent, outcome.report(reason)))
      // A write of the client is a note. A `false` in the file is a warning, because the person must correct it.
      case Entry.ReasoningProved(proof) =>
        val (glyph, tone) = if proof.wrote then (g.arrow, Tone.Dim) else (g.warn, Tone.Warn)
        (screen, Vector(Row.of(s"  $glyph ${printable(proof.words)}", tone)))
      // A call again is a repair, so its line is a note. An overflow that ended the step is a warning
      // (CODE_HARNESS_CONTEXT.md, 8.1, rule 8).
      case Entry.Overflowed(facts) =>
        val (glyph, tone) = facts.result match
          case OverflowResult.CalledAgain                                                         => (g.arrow, Tone.Dim)
          case OverflowResult.NotSmaller | OverflowResult.RefusedAgain | OverflowResult.NoRequest => (g.warn, Tone.Warn)
        (screen, Vector(Row.of(s"  $glyph ${printable(facts.words)}", tone)))
      case _ => (screen, Vector.empty)

  /** The rows of a message of the person in a replay. The first line starts with the prompt mark, and each other line
    * starts with two spaces. All the rows use the input background. The text goes through `printable`, which removes
    * control characters. In the live feed, the editor already shows these rows.
    */
  def typed(text: String, glyphs: Glyphs): Vector[Row] = marked(glyphs.prompt, Tone.InputMark, text, Tone.Input)

  /** The live block at `nowMillis`, for the session in `state`, with the activity of the host. A step with no `Acted`
    * shows `draft`, the text that the model writes now (CLI_SCREEN.md, 13).
    */
  def live(
      screen   : Screen,
      state    : SessionState,
      nowMillis: Long,
      look     : Look,
      activity : Option[Activity],
      draft    : Option[Draft] = None
  ): Live =
    val g    = look.glyphs
    val name = folderName(state)
    screen.turn match
      case None       => Live(Vector.empty, busy = false, title = s"dspy4s ${g.dot} $name")
      case Some(turn) =>
        val frame = g.spinner(((nowMillis / FrameMillis) % g.spinner.size).toInt)
        val step  = turn.steps.lastOption.filterNot(_.printed)
        val body  = step.toVector.flatMap { s =>
          if s.acted then liveStep(s, frame, look) else draft.toVector.flatMap(draftRows(_, look))
        }
        val rows = body :+ statusRow(turn, step, state, nowMillis, frame, activity, g)
        Live(
          if screen.inputGapPending then withInputGap(rows) else rows,
          busy = true,
          s"${g.reply} dspy4s ${g.dot} $name"
        )

  /** The footer: the folder, the mode, the model, the reasoning effort, the context, the memory, the jobs that run and
    * the calls that wait. `home` is the home folder, which the footer shows as `~`. A part with no value does not show.
    *
    * The effort is the effort of the model of the session (`Effort.of`). The context is the count of prompt tokens of
    * the last call to the policy (`context`), with the window of `facts` and the percent of it, as
    * `context 18k of 1M (2%)`. The memory is the size of the last view of the memory and its budget, in characters.
    *
    * The footer fits the line to `width` in this order (CLI_SCREEN.md, 14.3, choice 5):
    *
    *   1. When the full line fits, the footer shows it.
    *   2. Else the folder gets shorter (`folderForms`), and the footer takes the longest form whose line, with the
    *      memory part, fits.
    *   3. Else the memory part goes, and the footer takes the longest form of the folder whose line fits, the full
    *      folder first.
    *   4. Else the folder is `glyphs.more` and the end of its last part. The end fills the room that the other parts
    *      leave. With no room, the folder part is only `glyphs.more`, and the console cuts the rest at the width.
    *
    * The width counts UTF-16 units (`String.length`).
    */
  def footer(
      state  : SessionState,
      memory : Option[MemoryUse],
      jobs   : Int,
      home   : String,
      glyphs : Glyphs,
      context: Option[ContextUse] = None,
      facts  : ModelFacts         = ModelFacts.unknown,
      width  : Int                = Int.MaxValue
  ): Row =
    val path  = folderOf(state)
    val shown = visible(
      if home.nonEmpty && (path == home || path.startsWith(home + "/")) then "~" + path.drop(home.length) else path
    )
    val pending = state.pending.size
    val head    = Vector(
      Some(modeName(state.config.mode)),
      Option.when(state.config.model.model.nonEmpty)(visible(state.config.model.model)),
      Effort.of(state.config.model).map(level => s"reasoning ${visible(level)}"),
      context.map(use => s"context ${contextWords(use, facts.window, "")}")
    ).flatten
    val kept = memory.map(m => s"memory ${thousands(m.chars)} of ${thousands(m.budget)} chars")
    val tail = Vector(
      Option.when(jobs > 0)(count(jobs, "job")),
      Option.when(pending > 0)(if pending == 1 then "1 call waits" else s"$pending calls wait")
    ).flatten
    val lean = head ++ tail
    // The line with the folder part `folder`, and with no folder part for an empty folder.
    def line(folder: String, parts: Vector[String]): String =
      "  " + (Option.when(folder.nonEmpty)(folder).toVector ++ parts).mkString(s" ${glyphs.dot} ")
    val forms                                         = folderForms(shown, glyphs)
    def fitted(parts: Vector[String]): Option[String] = forms.iterator.map(line(_, parts)).find(_.length <= width)
    // Rule 4: `glyphs.more` and the end of the last part fill the room that the other parts leave.
    def cut: String =
      if shown.isEmpty then line("", lean)
      else
        val last = shown.split('/').filter(_.nonEmpty).lastOption.getOrElse(shown)
        line(glyphs.more + textSuffix(last, width - line(glyphs.more, lean).length), lean)
    Row.of(fitted(head ++ kept ++ tail).orElse(fitted(lean)).getOrElse(cut), Tone.Dim)

  /** The forms of the folder `shown` for the footer, in the order that the footer tries them: the folder, then the
    * shorter forms. A shorter form is `glyphs.more`, a `/` and the last k parts of the folder, for k from the count of
    * parts less one down to 1. A folder of one part has no shorter form (CLI_SCREEN.md, 14.3, choice 5).
    */
  private def folderForms(shown: String, g: Glyphs): Vector[String] =
    val parts = shown.split('/').toVector.filter(_.nonEmpty)
    shown +: (parts.size - 1 to 1 by -1).toVector.map(k => s"${g.more}/${parts.takeRight(k).mkString("/")}")

  /** The context of `use` in words: the prompt tokens, and with a window `window`, the window with `unit` and the
    * percent, as `18k of 1M (2%)` or `18k of 1M tokens (2%)`. With no window, the count with `unit`.
    */
  private[cli] def contextWords(use: ContextUse, window: Option[Long], unit: String): String =
    window.fold(s"${tokens(use.prompt)}$unit")(w =>
      s"${tokens(use.prompt)} of ${tokens(w)}$unit (${percent(use.prompt, w)})"
    )

  /** The rows of `/show id`: a cell (`12`) or a call (`12.0`), in full. An unknown id gives an error text. */
  def show(screen: Screen, id: String, look: Look): Either[String, Vector[Row]] =
    val unknown = Left(s"The session has no cell $id and no call $id.")
    id.split('.') match
      case Array(cell) =>
        cell.toLongOption.flatMap(screen.cells.get).fold(unknown)(c => Right(cellRows(c, Detail.Full, look.glyphs)))
      case Array(cell, n) =>
        val found =
          for
            c    <- cell.toLongOption.flatMap(screen.cells.get)
            k    <- n.toIntOption
            call <- c.calls.find(_.id.n == k)
          yield callRow(call, "  ", look.glyphs) +: resultRows(call, "    ", Int.MaxValue, look.glyphs)
        found.toRight(unknown.value)
      case _ => unknown

  // ── The rows of a step ──

  /** The rows of a step that ends: the reasoning, then the reply, or the text with its cell and the approval cards. A
    * reply that did not parse has its own line (`unparsedRows`).
    */
  private def stepRows(step: StepView, look: Look): Vector[Row] =
    val g = look.glyphs
    reasoningRows(step.reasoning, look.reasoning, g) ++
      (step.cell match
        case None       => if step.text.strip.nonEmpty then Row.of("") +: replyRows(step.text, look) else Vector.empty
        case Some(cell) => textRows(step.text, look) ++ cellRows(cell, look.detail, g) ++
            step.asked.flatMap(askedRows(_, _, g))) ++
      step.unparsed.toVector.flatMap(unparsedRows(_, look.detail, g))

  /** The line of a reply that did not parse (CLI_SCREEN.md, 3), in the style of a cell that did not compile: a mark of
    * failure and the first line of the parse error. With `Full`, the start of the reply comes after it.
    */
  private def unparsedRows(reply: UnparsedView, detail: Detail, g: Glyphs): Vector[Row] =
    val error = cut(firstLine(printable(reply.error)), ArgChars, g)
    val head  = Row(Vector(
      Span(s"  ${g.fail} ", Tone.Bad),
      Span(s"The reply did not follow the field format ${g.dot} $error", Tone.Dim)
    ))
    if detail == Detail.Full then head +: cutRows(reply.start, "    ", OutputLines, g) else Vector(head)

  private def reasoningRows(reasoning: String, view: ReasoningView, g: Glyphs): Vector[Row] =
    val text = reasoning.strip
    if text.isEmpty then Vector.empty
    else
      view match
        case ReasoningView.Off  => Vector.empty
        case ReasoningView.Line =>
          Vector(Row.of(s"  ${g.closed} Reasoning ${g.dot} ${count(text.length, "character")}", Tone.Dim))
        case other => reasoningText(text, other).toVector.flatMap(_.linesIterator).map(line =>
            Row.of("  " + printable(line), Tone.Dim)
          )

  /** The text of the model as Markdown (`MarkdownRows`), after two spaces, or no row for a blank text. A blank row
    * stays blank.
    */
  private def textRows(text: String, look: Look): Vector[Row] =
    if text.isBlank then Vector.empty
    else
      MarkdownRows.of(text, look.width - 2, look.glyphs).map(row =>
        if row.spans.isEmpty then row else Row(MarkdownRows.compact(Span("  ", Tone.Plain) +: row.spans))
      )

  /** The reply of the model as Markdown: the rows of `textRows`, with `glyphs.reply` in the accent tone in place of the
    * two spaces of the first row.
    */
  private def replyRows(text: String, look: Look): Vector[Row] =
    MarkdownRows.of(text, look.width - 2, look.glyphs).zipWithIndex.map { (row, i) =>
      val mark = if i == 0 then Span(s"${look.glyphs.reply} ", Tone.Accent) else Span("  ", Tone.Plain)
      if i > 0 && row.spans.isEmpty then row else Row(MarkdownRows.compact(mark +: row.spans))
    }

  /** `text` with `glyph` in `tone` before its first line, and each other line after two spaces in `textTone`. */
  private def marked(glyph: String, tone: Tone, text: String, textTone: Tone = Tone.Plain): Vector[Row] =
    printable(text.strip).linesIterator.toVector.zipWithIndex.map { (line, i) =>
      if i == 0 then Row(Vector(Span(s"$glyph ", tone), Span(line, textTone))) else Row.of("  " + line, textTone)
    }

  private def askedRows(seq: Long, rule: GuardRule, g: Glyphs): Vector[Row] =
    val allow     = s"/allow $seq once"
    val lifetimes =
      if rule.op == GuardRule.HostExecOp then s"$allow ${g.dot} /allow if only one call waits"
      else s"$allow ${g.dot} /allow $seq turn ${g.dot} /allow $seq session"
    Vector(
      Row.of(s"  ${g.warn} The call $seq needs your approval", Tone.Warn),
      Row.of(s"    ${printable(callText(rule))}"),
      Row.of(
        s"    $lifetimes ${g.dot} a message refuses the call",
        Tone.Dim
      )
    )

  // ── The rows of a cell ──

  /** The summary line of `cell`, or with `Full` its code, each call with its result, and its outcome. */
  private def cellRows(cell: CellView, detail: Detail, g: Glyphs): Vector[Row] =
    val failed = cell.end.exists(e => failure(e.outcome))
    val glyph  = if failed then g.fail else if detail == Detail.Full then g.open else g.closed
    val head   = Row(Vector(
      Span(s"  $glyph ", if failed then Tone.Bad else Tone.Dim),
      Span(summary(cell, g), Tone.Dim),
      Span(s"  #${cell.id}", Tone.Dim)
    ))
    if detail == Detail.Compact then Vector(head)
    else
      head +:
        (codeRows(cell.code, Int.MaxValue, g) ++
          cell.calls.flatMap(c => callRow(c, "    ", g) +: resultRows(c, "      ", ResultLines, g)) ++
          cell.end.toVector.flatMap(outcomeRows(_, g)))

  private def codeRows(code: String, most: Int, g: Glyphs): Vector[Row] =
    val lines = printable(code).linesIterator.toVector
    val shown = lines.take(most).map(line => Row(Vector(Span(s"    ${g.bar} ", Tone.Dim), Span(line, Tone.Plain))))
    if lines.size <= most then shown
    else shown :+ Row.of(s"    ${g.bar} ${g.more} +${count(lines.size - most, "line")}", Tone.Dim)

  /** The line of a call: its glyph, what it does, its exit code or other problem, its time and its id. */
  private def callRow(call: CallView, indent: String, g: Glyphs): Row = callRowWith(call, indent, g, g.ok)

  private def callRowWith(call: CallView, indent: String, g: Glyphs, openGlyph: String): Row =
    val (glyph, tone, notes) = call.end match
      case None              => (openGlyph, Tone.Accent, Vector.empty)
      case Some((result, _)) => result match
          case EffectResult.Value(_, rendered) => exitOf(rendered) match
              case Some(code) => (g.fail, Tone.Bad, Vector(s"exit $code"))
              case None       => (g.ok, Tone.Good, Vector.empty)
          case EffectResult.Error(message)   => (g.fail, Tone.Bad, Vector(cut(firstLine(message), ArgChars, g)))
          case EffectResult.NeedsApproval(_) => (g.warn, Tone.Warn, Vector("waits for your approval"))
          case EffectResult.Unknown          => (g.fail, Tone.Bad, Vector("unknown"))
    val time = call.end.map((_, end) => seconds(end - call.startMillis))
    val text = (callLine(call, g) +: (notes ++ time)).mkString(s" ${g.dot} ")
    // The id is for `/show`, so only a call that ended shows it.
    val id = call.end.map(_ => Span(s"  #${jobName(call.id)}", Tone.Dim))
    Row(Vector(Span(s"$indent$glyph ", tone), Span(text, Tone.Plain)) ++ id)

  /** The result of a call, at most `most` lines, after `indent`. */
  private def resultRows(call: CallView, indent: String, most: Int, g: Glyphs): Vector[Row] =
    val text = call.end.map(_._1) match
      case Some(EffectResult.Value(_, rendered)) => rendered
      case Some(EffectResult.Error(message))     => message
      case _                                     => ""
    cutRows(text, indent, most, g)

  private def outcomeRows(end: CellEnd, g: Glyphs): Vector[Row] =
    def line(ok: Boolean, text: String): Row =
      Row(Vector(
        Span(s"    ${if ok then g.ok else g.fail} ", if ok then Tone.Good else Tone.Bad),
        Span(text, Tone.Plain)
      ))
    val lines  = printable(end.output).linesIterator.toVector
    val output = cutRows(end.output, "      ", OutputLines, g)
    end.outcome match
      case CellOutcome.Ok                => line(true, s"The cell ended ${g.dot} ${count(lines.size, "line")} of output") +: output
      case CellOutcome.Submitted(_)      => line(true, "The cell submitted a value") +: output
      case CellOutcome.CompileError(all) =>
        line(false, s"The cell did not compile ${g.dot} ${count(errorCount(all), "error")}") +:
          all.flatMap(d => cutRows(d, "      ", OutputLines, g))
      case CellOutcome.Failed(exception) =>
        line(false, s"The cell failed: ${cut(firstLine(exception), ArgChars, g)}") +: output
      case CellOutcome.TimedOut(millis) =>
        line(false, s"The cell stopped at its time limit ${g.dot} ${millis / 1000} s") +: output

  /** The lines of `text` after `indent`, at most `most`, and a note of the rest. */
  private def cutRows(text: String, indent: String, most: Int, g: Glyphs): Vector[Row] =
    val lines = printable(text).linesIterator.toVector
    val shown = lines.take(most).map(line => Row.of(indent + line, Tone.Dim))
    if lines.size <= most then shown
    else shown :+ Row.of(s"$indent${g.more} +${count(lines.size - most, "line")}", Tone.Dim)

  /** The summary of a cell: what its calls did, its problem, and its time. */
  private def summary(cell: CellView, g: Glyphs): String =
    val verbs  = callVerbs(cell.calls)
    val dot    = s" ${g.dot} "
    val time   = cell.end.map(e => seconds(e.atMillis - cell.startMillis))
    val output = cell.end.map(e => printable(e.output).linesIterator.size).filter(_ > 0)
    cell.end.map(_.outcome) match
      case Some(CellOutcome.CompileError(all)) => s"The cell did not compile${dot}${count(errorCount(all), "error")}"
      case Some(CellOutcome.Failed(exception)) =>
        val problem = cut(firstLine(exception), ArgChars, g)
        if verbs.isEmpty then s"The cell failed: $problem" else s"${capital(verbs)}, then the cell failed: $problem"
      case Some(CellOutcome.TimedOut(millis)) => s"The cell stopped at its time limit$dot${millis / 1000} s"
      case outcome                            =>
        val base =
          if verbs.isEmpty then "Ran a cell" +: output.map(n => s"${count(n, "line")} of output").toVector
          else Vector(capital(verbs))
        val exit = cell.calls.iterator.flatMap(c => c.end.collect { case (EffectResult.Value(_, r), _) => r }).flatMap(
          exitOf
        ).nextOption()
        val asked = Option.when(cell.calls.exists(_.end.exists {
          case (EffectResult.NeedsApproval(_), _) => true
          case _                                  => false
        }))("waits for your approval")
        val submit = outcome.collect { case CellOutcome.Submitted(_) => "submitted" }
        (base ++ exit.map(c => s"exit $c") ++ asked ++ submit ++ time).mkString(dot)

  /** The number of the errors of a cell that did not compile. For a type error, the REPL gives one element for each
    * line of the text of the compiler, and the last line gives the count, for example `2 errors found`. For an error of
    * the parser, the REPL gives one element for each error, and no line with the count. In the two forms, the REPL can
    * add one element `Hint: ...`, and this element is not an error. Old journals keep these forms, so the screen counts
    * here, and the REPL keeps its form.
    */
  private def errorCount(diagnostics: Vector[String]): Int =
    diagnostics.map(_.strip).collect { case ErrorsFound(n) => n.toIntOption }.flatten.lastOption.getOrElse(
      diagnostics.count(!_.startsWith("Hint:"))
    )

  /** What the calls of a cell did, in the order of the first call of each kind. */
  private def callVerbs(calls: Vector[CallView]): String =
    val kinds = calls.map(c => kindOf(c.op) -> c)
    kinds.map(_._1).distinct.map { kind =>
      val same = kinds.collect { case (k, c) if k == kind => c }
      kind match
        case "exec"     => s"ran ${count(same.size, "command")}"
        case "spawn"    => startedJobs(same)
        case "read"     => s"read ${count(filesOf(same), "file")}"
        case "grep"     => s"searched ${count(filesOf(same), "file")}"
        case "write"    => s"wrote ${count(same.size, "file")}"
        case "edit"     => s"edited ${count(same.size, "file")}"
        case "ask"      => s"asked the model ${count(same.map(questions).sum, "question")}"
        case "rlm"      => s"ran ${count(same.size, "sub-program")}"
        case "load"     => "read the store"
        case "store"    => "wrote the store"
        case "zoom"     => "read the memory"
        case "search"   => "searched the memory"
        case "jobs"     => s"looked at ${count(same.size, "job")}"
        case "sessions" => "listed the sessions"
        case "tell"     => s"sent ${count(same.size, "message")}"
        case "start"    => s"started ${count(same.size, "session")}"
        case "observe"  => s"ran ${count(same.size, "probe")}"
        case other      => s"called $other"
    }.mkString(", ")

  /** The verb of the calls of `spawn`: the name of the job for one call, else the number of the jobs. */
  private def startedJobs(spawns: Vector[CallView]): String =
    if spawns.size == 1 then s"started job ${jobName(spawns.head.id)}" else s"started ${spawns.size} jobs"

  private def kindOf(op: String): String =
    op match
      case "readLines" | "fileSize"       => "read"
      case "llmQuery" | "llmQueryBatched" => "ask"
      case "rlm" | "rlmBatched"           => "rlm"
      case "load" | "keys"                => "load"
      case "stopJob" | "jobOutput"        => "jobs"
      case other                          => other

  /** The number of the files of the file calls `calls`: one for each path, also for many calls of one file. */
  private def filesOf(calls: Vector[CallView]): Int =
    calls.map(_.args).map {
      case Json.Object(fields) => fields.collectFirst { case ("path", Json.String(path)) => path }
      case _                   => None
    }.distinct.size

  /** The questions of a call to the model: the prompts of a batch, else one. */
  private def questions(call: CallView): Int =
    call.args match
      case Json.Object(fields) => fields.collectFirst { case ("prompts", Json.Array(items)) => items.size }.getOrElse(1)
      case _                   => 1

  /** What a call does, on one line. A call with no label of its own shows its name, and its arguments as JSON when it
    * has arguments. So a call with no arguments, for example `now()`, shows no `null`. A zoom into another session
    * names that session as `tell` and `observe` do, for example `zoom s-1: 0.0`. A zoom of this session shows only the
    * reference, for example `zoom 3.5`.
    */
  private def callLine(call: CallView, g: Glyphs): String =
    def field(name: String): String =
      call.args match
        case Json.Object(fields) => fields.collectFirst { case (`name`, Json.String(text)) => text }.getOrElse("")
        case _                   => ""
    def arg(name: String): String                = oneLine(field(name), g)
    def number(name: String): Option[BigDecimal] =
      call.args match
        case Json.Object(fields) => fields.collectFirst { case (`name`, Json.Number(n)) => n }
        case _                   => None
    def range: String =
      (number("from"), number("count")) match
        case (Some(from), Some(n)) => s" lines $from-${from + n - 1}"
        case _                     => ""
    // A grep of the whole file has from 1 and to Long.MaxValue, and its line names no range.
    def searched: String =
      (number("from"), number("to")) match
        case (Some(from), Some(to)) if to < BigDecimal(Long.MaxValue) => s" lines $from-$to"
        case (Some(from), _) if from > 1                              => s" from line $from"
        case _                                                        => ""
    call.op match
      case "exec"            => s"$$ ${arg("command")}"
      case "spawn"           => s"$$ ${arg("command")} ${g.dot} job ${jobName(call.id)}"
      case "read"            => s"read ${arg("path")}"
      case "readLines"       => s"read ${arg("path")}$range"
      case "fileSize"        => s"size of ${arg("path")}"
      case "grep"            => s"grep ${arg("pattern")} in ${arg("path")}$searched"
      case "write"           => s"write ${arg("path")}"
      case "edit"            => s"edit ${arg("path")}"
      case "llmQuery"        => "ask the model"
      case "llmQueryBatched" => s"ask the model ${g.dot} ${count(questions(call), "question")}"
      case "rlm"             => s"run a sub-program: ${arg("task")}"
      case "rlmBatched"      => "run sub-programs"
      case "load"            => s"load ${arg("key")}"
      case "store"           => s"store ${arg("key")}"
      case "keys"            => "keys of the store"
      case "zoom"            => Vector(arg("session"), arg("ref")).filter(_.nonEmpty).mkString("zoom ", ": ", "")
      case "search"          => Vector(arg("session"), arg("query")).filter(_.nonEmpty).mkString("search ", ": ", "")
      case "stopJob"         => "stop a job"
      case "jobOutput"       => "read the output of a job"
      case "sessions"        => "list the sessions"
      case "tell"            => s"tell ${arg("session")}: ${arg("message")}"
      case "start"           => s"start a session: ${arg("goal")}"
      case "observe"         => s"observe ${arg("session")}: ${arg("question")}"
      case other             => call.args match
          case Json.Null                             => visible(other)
          case Json.Object(fields) if fields.isEmpty => visible(other)
          case args                                  => s"${visible(other)} ${cut(visible(args.print), ArgChars, g)}"

  /** The first line of `text` with each hidden character as an escape, cut, and a note of the other lines. */
  private def oneLine(text: String, g: Glyphs): String =
    val lines = text.linesIterator.toVector
    val first = cut(visible(lines.headOption.getOrElse("")), ArgChars, g)
    if lines.size <= 1 then first else s"$first (+${count(lines.size - 1, "line")})"

  // ── The live block and the end of a turn ──

  /** The rows of the draft of a step (CLI_SCREEN.md, 13): the reasoning in the view of `look`, then the last lines of
    * the text with a note of the lines above them.
    */
  private def draftRows(draft: Draft, look: Look): Vector[Row] =
    val g         = look.glyphs
    val reasoning = look.reasoning match
      case ReasoningView.Short => lastRows(draft.thought, DraftShort, s"  ${g.bar} ", Tone.Dim, g)
      case ReasoningView.Full  => lastRows(draft.thought, DraftFull, s"  ${g.bar} ", Tone.Dim, g)
      case other               => reasoningRows(draft.thought, other, g)
    reasoning ++ lastOf(textRows(draft.text, look), DraftText, "  ", g)

  /** The last `most` lines of `text` after `prefix`, in `tone`, with a dim row of the number of lines above them. */
  private def lastRows(text: String, most: Int, prefix: String, tone: Tone, g: Glyphs): Vector[Row] =
    val lines = if text.strip.isEmpty then Vector.empty else printable(text.strip).linesIterator.toVector
    lastOf(lines.map(line => Row.of(prefix + line, tone)), most, prefix, g)

  /** The last `most` rows of `rows`, with a dim row of the number of rows above them after `prefix`. */
  private def lastOf(rows: Vector[Row], most: Int, prefix: String, g: Glyphs): Vector[Row] =
    val shown = rows.takeRight(most)
    val above = rows.size - shown.size
    Option.when(above > 0)(Row.of(s"$prefix${g.more} +${count(above, "line")}", Tone.Dim)).toVector ++ shown

  private def liveStep(step: StepView, frame: String, look: Look): Vector[Row] =
    val g = look.glyphs
    textRows(step.text, look) ++ step.cell.toVector.flatMap { cell =>
      val most = if look.detail == Detail.Full then Int.MaxValue else CodeLines
      Row(Vector(Span(s"  ${g.open} ", Tone.Dim), Span(s"Cell #${cell.id}", Tone.Dim))) +:
        (codeRows(cell.code, most, g) ++ cell.calls.flatMap { c =>
          callRowWith(c, "    ", g, frame) +:
            (if look.detail == Detail.Full then resultRows(c, "      ", ResultLines, g) else Vector.empty)
        })
    }

  private def statusRow(
      turn     : TurnView,
      step     : Option[StepView],
      state    : SessionState,
      nowMillis: Long,
      frame    : String,
      activity : Option[Activity],
      g        : Glyphs
  ): Row =
    val open  = step.flatMap(_.cell).filter(_.end.isEmpty)
    val label =
      if turn.stopping then Some("the turn stops")
      else
        activity match
          case Some(Activity.MemorySummaries(done, total)) if step.exists(!_.acted) =>
            Some(s"the memory: $done of $total summaries")
          case _ => None
    val parts = Vector(Some(whole(nowMillis - turn.startMillis))) ++ Vector(
      turn.steps.lastOption.map(s => s"step ${s.step + 1} of ${state.config.steps}"),
      label,
      Some("ctrl-c stops"),
      Option.when(open.isDefined)("ctrl-o details")
    )
    Row(Vector(Span(s"$frame ", Tone.Accent), Span(parts.flatten.mkString(s" ${g.dot} "), Tone.Dim)))

  private def endRows(turn: Option[TurnView], outcome: TurnOutcome, at: Long, look: Look): Vector[Row] =
    val g     = look.glyphs
    val steps = turn.fold(0)(_.steps.size)
    val cells = turn.fold(0)(_.steps.count(_.cell.isDefined))
    val facts = s" ${g.dot} ${count(steps, "step")} ${g.dot} ${count(cells, "cell")} ${g.dot} " +
      seconds(at - turn.fold(at)(_.startMillis))
    val (mark, tone, words) = outcome match
      case TurnOutcome.Replied(_)    => ("", Tone.Dim, "Done")
      case TurnOutcome.Submitted(_)  => ("", Tone.Dim, s"Done ${g.dot} submitted")
      case TurnOutcome.Aborted       => (s"${g.stop} ", Tone.Warn, "Stopped")
      case TurnOutcome.Exhausted     => ("", Tone.Dim, "Step limit")
      case TurnOutcome.Failed(error) =>
        (s"${g.fail} ", Tone.Bad, s"Failed: ${cut(firstLine(printable(error)), ArgChars, g)}")
      case TurnOutcome.Crashed => (s"${g.fail} ", Tone.Bad, "The turn crashed")
    // The value of submit is the result of the turn, so it prints as the reply. A reply prints in its step.
    val result = outcome match
      case TurnOutcome.Submitted(Json.String(value)) => replyRows(value, look)
      case TurnOutcome.Submitted(value)              => marked(g.reply, Tone.Accent, value.print)
      case _                                         => Vector.empty
    val before = if result.isEmpty then result else Row.of("") +: result
    before ++ Vector(Row.of(""), Row(Vector(Span(s"  $mark", tone), Span(words + facts, Tone.Dim))))

  // ── Words, numbers and times ──

  private def failure(outcome: CellOutcome): Boolean =
    outcome match
      case CellOutcome.CompileError(_) | CellOutcome.Failed(_) | CellOutcome.TimedOut(_) => true
      case _                                                                             => false

  private def exitOf(rendered: String): Option[Int] =
    ExitCode.findAllMatchIn(rendered).toVector.lastOption.flatMap(_.group(1).toIntOption).filter(_ != 0)

  private def capital(text: String): String = text.take(1).toUpperCase + text.drop(1)

  private def firstLine(text: String): String = text.linesIterator.nextOption().getOrElse("").strip

  private def cut(text: String, most: Int, g: Glyphs): String =
    if text.length <= most then text else textPrefix(text, most) + g.more

  /** A time with one decimal under ten seconds, whole seconds under a minute, then minutes and seconds. */
  private def seconds(millis: Long): String =
    val ms = millis.max(0L)
    if ms < 10_000 then "%.1f s".formatLocal(java.util.Locale.ROOT, ms / 1000.0)
    else whole(ms)

  /** A time in whole seconds under a minute, then minutes and seconds. */
  private def whole(millis: Long): String =
    val s = millis.max(0L) / 1000
    if s < 60 then s"$s s" else s"${s / 60} m ${s % 60} s"

  /** A number of characters in thousands, for the footer. */
  private def thousands(n: Int): String = if n >= 1000 then s"${n / 1000}k" else n.toString

  /** A count of tokens in a few characters: a count under 1,000 as it is, a count under 1,000,000 in whole thousands
    * (`18k`), and a larger count in millions with one decimal and no `.0` (`1M`, `1.6M`).
    */
  private[cli] def tokens(n: Long): String =
    if n < 1_000 then n.toString
    else if n < 1_000_000 then s"${n / 1_000}k"
    else
      val millions = (BigDecimal(n) / 1_000_000).setScale(1, BigDecimal.RoundingMode.HALF_UP)
      s"${millions.bigDecimal.stripTrailingZeros.toPlainString}M"

  /** The part `part` of `whole` as a whole percent, or `<1%` under 1%. */
  private def percent(part: Long, whole: Long): String =
    val exact = part.toDouble * 100 / whole
    if exact < 1 then "<1%" else s"${math.round(exact)}%"

  private def folderOf(state: SessionState): String =
    state.config.scope match
      case Scope.Home(path)              => path
      case Scope.Directory(path)         => path
      case Scope.Worktree(path, _, _, _) => path
      case Scope.Scratch(path)           => path
      case Scope.Fork(path, _)           => path

  private def folderName(state: SessionState): String =
    val folder = folderOf(state)
    visible(folder.split('/').filter(_.nonEmpty).lastOption.getOrElse(folder))

  private def flush(screen: Screen, look: Look): (Screen, Vector[Row]) =
    screen.turn.flatMap(_.steps.lastOption).filterNot(_.printed) match
      case Some(step) => (screen.withStep(_.copy(printed = true)), stepRows(step, look))
      case None       => (screen, Vector.empty)

  /** `calls` with the end `end` on the call `id`. A cell runs one guest call at a time, so the call that ends is the
    * last one, and the search from the end stops at once. Thus each entry of a cell costs a constant time, and the
    * screen of a cell with many calls draws in linear time. In a live run of 2026-11-16, each end mapped all the calls
    * of the cell, and the client could not open a session whose cell had 251,090 calls. A call that is not the last one
    * still gets its end. An unknown id changes no call.
    */
  private def endCall(calls: Vector[CallView], id: EffectId, end: (EffectResult, Long)): Vector[CallView] =
    val i = calls.lastIndexWhere(_.id == id)
    if i < 0 then calls else calls.updated(i, calls(i).copy(end = Some(end)))

  // A change of the last step or of its cell copies no list of calls: `Vector.updated`, `Vector.:+` and `Map.updated`
  // keep the old structure. So each entry costs a constant time, also in a cell with many calls.
  extension (screen: Screen)
    private def withTurn(f: TurnView => TurnView): Screen = screen.copy(turn = screen.turn.map(f))
    private def withStep(f: StepView => StepView): Screen =
      screen.withTurn(t =>
        t.steps.lastOption.fold(t)(last => t.copy(steps = t.steps.updated(t.steps.size - 1, f(last))))
      )
    private def withCell(f: CellView => CellView): Screen =
      val changed = screen.withStep(s => s.copy(cell = s.cell.map(f)))
      changed.turn.flatMap(_.steps.lastOption).flatMap(_.cell).fold(changed)(c =>
        changed.copy(cells = changed.cells.updated(c.id, c))
      )
