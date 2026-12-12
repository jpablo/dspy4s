package dspy4s.harness.cli

import dspy4s.harness.host.jobName
import dspy4s.harness.textPrefix
import dspy4s.harness.kernel.{
  ArgMatch,
  EffectResult,
  Entry,
  GuardRule,
  JobSelector,
  Logged,
  ModelChoice,
  Source,
  TurnOutcome,
  grouped
}
import zio.blocks.schema.json.Json

/** The most lines of the output of a cell that the terminal shows. */
private val OutputLines = 40

/** The most characters of the reasoning of a step that `ReasoningView.Short` shows. */
private val ShortReasoning = 400

/** The most characters of a command that the line of the start of a call shows. */
private val CommandChars = 160

/** The text of an entry for the terminal (CODE_HARNESS_DESIGN.md, 10.1), or none for an entry that the person does not
  * need to see.
  *
  *   - `Acted`: the reasoning of the step as `reasoning` sets, the text of the step, and the code of its cell, if any.
  *     Each line of the reasoning starts with a bar, so that the reasoning is different from the text.
  *   - `EffectStarted` of `exec` or `spawn`: its command in quotes, cut to a few characters with a note of the rest. A
  *     command can take a long time, and this text shows the person that the session is not stuck. The other calls give
  *     none, because they are quick.
  *   - `Observed`: a first line with the outcome of the cell in words after `> ` (`CellOutcome.words`), then the output
  *     of the cell, cut to a few lines with a note of the rest.
  *   - `EffectDone` with `NeedsApproval`: the call in quotes, and the commands that answer it with the number of the
  *     call, which is the `seq` of the entry (5.5).
  *   - `TurnEnded`: the first line of the report to the owner (`TurnOutcome.report`), apart from `Replied`, whose text
  *     the `Acted` already showed.
  *   - `StopRequested`, `JobsStopRequested`, `Granted` and `Ended`: one line each. A stopped job has its `jobName`.
  *     `Granted` gives the lifetime of the grant in words (`GrantLifetime.words`), for example `Allowed for this turn:
  *     `. `Ended` gives the text of `SessionOutcome.report`, as the report to the owner.
  *   - `ReasoningProved`: the line of docs/code-harness/PROVIDERS.md, 15.2, with the model, the proof and the provider
  *     file (`ReasoningProof.words`).
  *   - `Unparsed`: the parse error of a reply that did not follow the field format, and the start of that reply on the
  *     next lines (CODE_HARNESS_DESIGN.md, 9).
  *   - `Overflowed`: the refusal of a request as too long, what the tail of the model uses now, and what the step did
  *     (`OverflowFacts.words`, CODE_HARNESS_CONTEXT.md, 8.1, rule 8).
  *   - An `Input` from a source that is not `User`, for example the message at the end of a job: its text after the
  *     sender in words (`sourceWords`), for example `[the session s9] text`.
  *   - The other entries give none. A `StepStarted` gives none too: the status line of the editor shows the step while
  *     it runs, with a spinner and the time (`Screen.live`). A `JobEnded` gives none: `/jobs` shows the end of a job,
  *     and a job with `report` sends a message. A message of the person gives none: in the live feed, the terminal
  *     already shows the line that the person typed, and a replay prints that line with `Screen.typed`.
  */
def entryText(logged: Logged, reasoning: ReasoningView = ReasoningView.Short): Option[String] =
  rawText(logged, reasoning).map(printable)

/** `text` with no control character apart from a new line: a tab becomes two spaces, and the other control characters
  * go. A mark that changes the direction of the text becomes a visible escape such as `\u202E`. So the output of a cell
  * or the text of a model cannot send escape sequences to the terminal, or turn the text around.
  */
private[cli] def printable(text: String): String =
  text.flatMap {
    case '\n'                           => "\n"
    case '\t'                           => "  "
    case c if Character.isISOControl(c) => ""
    case c if direction(c.toInt)        => escape(c.toInt)
    case c                              => c.toString
  }

/** `text` with each line that is wider than `width` columns in rows of at most `width` columns, for a console that
  * shows the text in a terminal of that width (CLI_SCREEN.md, 15). A row breaks at a space, and the spaces of the break
  * go. The first row of a line keeps the indent of the line when the first word fits after it. A word wider than
  * `width` breaks at the width, as in `MarkdownRows`. A line that fits stays as it is. Before 2026-12-08, the terminal
  * broke the text of a command, for example the text of `/providers add`, in the middle of a word. A width of 0 or less
  * gives `text`.
  */
private[cli] def wrapText(text: String, width: Int): String =
  if width <= 0 then text else text.split("\n", -1).iterator.flatMap(wrapLine(_, width)).mkString("\n")

/** The words of a line, each with the spaces before it. */
private val SpacedWord = " *[^ ]+".r

/** The rows of `line` (`wrapText`). */
private def wrapLine(line: String, width: Int): Vector[String] =
  if MarkdownRows.columns(line) <= width then Vector(line)
  else
    final case class Fill(rows: Vector[String], current: String, used: Int)
    val filled = SpacedWord.findAllIn(line).foldLeft(Fill(Vector.empty, "", 0)) { (fill, spaced) =>
      val size = MarkdownRows.columns(spaced)
      if fill.current.nonEmpty && fill.used + size <= width then
        Fill(fill.rows, fill.current + spaced, fill.used + size)
      else
        val rows = if fill.current.nonEmpty then fill.rows :+ fill.current else fill.rows
        // The first word of the line keeps its indent when the two fit, and a word on a new row has no space before
        // it.
        val word   = if rows.isEmpty && size <= width then spaced else spaced.dropWhile(_ == ' ')
        val pieces = wordPieces(word, width)
        Fill(rows ++ pieces.init, pieces.last, MarkdownRows.columns(pieces.last))
    }
    if filled.current.nonEmpty || filled.rows.isEmpty then filled.rows :+ filled.current else filled.rows

/** The pieces of `word`, each at most `width` columns wide, and at least one character. */
private def wordPieces(word: String, width: Int): Vector[String] =
  val points = word.codePoints().toArray.toVector.map(cp => String(Character.toChars(cp)))
  points.foldLeft(Vector("")) { (pieces, point) =>
    val last = pieces.last
    if last.nonEmpty && MarkdownRows.columns(last + point) > width then pieces :+ point
    else pieces.init :+ (last + point)
  }

/** A command, an argument or another text that a model chose, as one line in quotes. A backslash, a quote, a new line,
  * a return and a tab have the escapes of JSON. Each other character that `hidden` names becomes a `\uXXXX` escape. So
  * the text cannot change the terminal, and two commands that differ do not look the same.
  */
private[cli] def inQuotes(text: String): String =
  val body = text.codePoints().toArray.map { cp =>
    if cp == '\\'.toInt then "\\\\"
    else if cp == '"'.toInt then "\\\""
    else if cp == '\n'.toInt then "\\n"
    else if cp == '\r'.toInt then "\\r"
    else if cp == '\t'.toInt then "\\t"
    else if hidden(cp) then escape(cp)
    else String(Character.toChars(cp))
  }
  "\"" + body.mkString + "\""

/** The number `n` and `noun`: `1 turn` for one, and the noun with an `s` for each other number, for example `0 turns`
  * and `2 turns`. The number has the commas of `grouped`, for example `1,200 lines`.
  */
private[cli] def count(n: Int, noun: String): String = if n == 1 then s"1 $noun" else s"${grouped(n.toLong)} ${noun}s"

/** `text` with a `\uXXXX` escape for each character that `inQuotes` escapes as hidden, and no other change. */
private[cli] def visible(text: String): String =
  text.codePoints().toArray.map(cp => if hidden(cp) then escape(cp) else String(Character.toChars(cp))).mkString

/** True for a character that a terminal does not show as itself, or shows as a plain space:
  *
  *   - a control character, a format character (for example a mark of the direction of the text), or a surrogate with
  *     no pair
  *   - a separator of lines or paragraphs, and each space apart from the plain space U+0020
  *   - a Hangul filler (U+115F, U+1160, U+3164, U+FFA0), which shows as nothing
  *   - a variation selector (U+FE00 to U+FE0F, U+E0100 to U+E01EF)
  */
private def hidden(cp: Int): Boolean =
  val kind = Character.getType(cp)
  Character.isISOControl(cp) || kind == Character.FORMAT ||
  (cp >= 0xd800 && cp <= 0xdfff) ||
  kind == Character.LINE_SEPARATOR || kind == Character.PARAGRAPH_SEPARATOR ||
  (kind == Character.SPACE_SEPARATOR && cp != ' '.toInt) || cp == 0x115f || cp == 0x1160 || cp == 0x3164 ||
  cp == 0xffa0 ||
  (cp >= 0xfe00 && cp <= 0xfe0f) ||
  (cp >= 0xe0100 && cp <= 0xe01ef)

/** True for a mark that changes the direction of the text: each Bidi_Control character of Unicode (U+061C, U+200E,
  * U+200F, U+202A to U+202E, U+2066 to U+2069).
  */
private def direction(cp: Int): Boolean =
  cp == 0x061c || cp == 0x200e || cp == 0x200f ||
    (cp >= 0x202a && cp <= 0x202e) ||
    (cp >= 0x2066 && cp <= 0x2069)

/** The `\uXXXX` escape of each UTF-16 unit of a code point. */
private def escape(cp: Int): String = Character.toChars(cp).map(c => f"\\u${c.toInt}%04x").mkString

private def rawText(logged: Logged, reasoning: ReasoningView): Option[String] =
  logged.entry match
    case Entry.Acted(thought, text, code) =>
      val parts = reasoningText(thought, reasoning).toVector ++ Vector(text).filter(_.nonEmpty) ++
        code.map(c => s"```scala\n$c\n```")
      Option.when(parts.nonEmpty)(parts.mkString("\n"))
    case Entry.EffectStarted(_, op, args)   => startText(op, args)
    case Entry.Observed(output, outcome, _) =>
      val lines = output.linesIterator.toVector
      val shown =
        if lines.size <= OutputLines then lines
        else lines.take(OutputLines) :+ s"[${lines.size - OutputLines} more lines]"
      Some((s"> ${outcome.words}" +: shown).mkString("\n"))
    case Entry.EffectDone(_, EffectResult.NeedsApproval(rule)) =>
      val how =
        if rule.op == GuardRule.HostExecOp then
          s"Use /allow ${logged.seq} once to approve this host command. Use /allow if only one call waits."
        else s"/allow ${logged.seq} allows it, with once, turn or session after the number."
      Some(s"A call waits for your approval: ${callText(rule)}. $how A message refuses the call.")
    case Entry.Unparsed(error, start) =>
      Some((s"The reply did not follow the field format, so no cell ran: $error" +: Vector(start).filter(_.nonEmpty))
        .mkString("\n"))
    case Entry.TurnEnded(TurnOutcome.Replied(_))              => None
    case Entry.TurnEnded(outcome)                             => Some(outcome.report)
    case Entry.StopRequested(reason)                          => Some(s"The turn stops: $reason.")
    case Entry.JobsStopRequested(which, reason)               => Some(s"${jobsWords(which)}: $reason.")
    case Entry.Granted(_, rule, lifetime)                     => Some(s"Allowed ${lifetime.words}: ${callText(rule)}.")
    case Entry.Ended(outcome, reason)                         => Some(outcome.report(reason))
    case Entry.ModelChanged(model)                            => Some(changedText(model))
    case Entry.GoalChanged(goal)                              => Some(s"The goal of the session: $goal")
    case Entry.StrategyChanged(name)                          => Some(strategyChangedText(name))
    case Entry.GoalLoopStarted(limit)                         => Some(loopStartText(limit))
    case Entry.GoalLoopEnded(why)                             => Some(why.report)
    case Entry.ReasoningProved(proof)                         => Some(proof.words)
    case Entry.Overflowed(facts)                              => Some(facts.words)
    case Entry.Input(_, text, _, from) if from != Source.User => Some(s"[${sourceWords(from)}] $text")
    case _                                                    => None

/** The line of the start of a goal loop with the limit `limit` (8.5). The terminal shows no line for each check. */
private[cli] def loopStartText(limit: Int): String =
  s"The goal loop starts: the session goes on by itself until its goal is met, at most $limit turns with no person. " +
    "/goal off ends it."

/** The sender of a message in words, for example `the session s9` for `Child(s9)`. */
private[cli] def sourceWords(source: Source): String =
  source match
    case Source.User               => "the person"
    case Source.Controller         => "the controller"
    case Source.Harness            => "the harness"
    case Source.Policy             => "the model"
    case Source.Child(session)     => s"the session ${session.value}"
    case Source.Parent(session, _) => s"the parent session ${session.value}"

/** The jobs of a stop in words, with the name of one job. */
private[cli] def jobsWords(which: JobSelector): String =
  which match
    case JobSelector.One(job)   => s"The job ${jobName(job)} stops"
    case JobSelector.OfLastTurn => "The jobs of the last turn stop"
    case JobSelector.All        => "Each job stops"

/** The reasoning of a step as `view` sets, each line after a bar, or none for an empty reasoning or `Off`. `Line` is
  * one line with the size of the reasoning. `Short` cuts the reasoning to `ShortReasoning` units, with no character cut
  * in two, and adds a note of the rest.
  */
private[cli] def reasoningText(reasoning: String, view: ReasoningView): Option[String] =
  val text = reasoning.strip
  if text.isEmpty || view == ReasoningView.Off then None
  else if view == ReasoningView.Line then
    Some(s"│ The reasoning has ${text.length} characters. /reasoning-display short shows it.")
  else
    val shown =
      if view == ReasoningView.Full || text.length <= ShortReasoning then text
      else
        val start = textPrefix(text, ShortReasoning)
        s"$start…\n[${text.length - start.length} more characters. /reasoning-display full shows all the reasoning of the " +
          "next steps.]"
    Some(shown.linesIterator.map(line => s"│ $line").mkString("\n"))

/** The text of the call of a rule: its op and its arguments. A call with a command, as `exec` and `spawn`, shows the
  * command in quotes. Other arguments show as JSON, with an escape for each hidden character.
  */
private[cli] def callText(rule: GuardRule): String =
  rule.args match
    case ArgMatch.Exact(value) if rule.op == GuardRule.HostExecOp =>
      val command = commandIn(value).fold(visible(value.print))(inQuotes)
      val cwd     = textArg(value, "directory").fold("")(path => s" in ${inQuotes(path)}")
      s"Run $command$cwd outside the sandbox"
    case ArgMatch.Exact(value)        => s"${rule.op} ${commandIn(value).fold(visible(value.print))(inQuotes)}"
    case ArgMatch.Prefix(field, text) => s"${rule.op} with $field starting with ${inQuotes(text)}"
    case ArgMatch.AnyArgs             => s"each call of ${rule.op}"

/** The text of the field `command` of `args`, if any. */
private[cli] def commandIn(args: Json): Option[String] = textArg(args, "command")

private def textArg(args: Json, name: String): Option[String] =
  args match
    case Json.Object(fields) => fields.iterator.collectFirst { case (`name`, Json.String(text)) => text }
    case _                   => None

/** The text of the start of a call: `$ "command"` for an `exec`, and `[job] $ "command"` for a `spawn`, which starts a
  * background job. Other calls, and a call with no `command` text, give none.
  */
private def startText(op: String, args: Json): Option[String] =
  val prefix = op match
    case "exec"  => Some("$ ")
    case "spawn" => Some("[job] $ ")
    case _       => None
  for
    start   <- prefix
    command <- commandIn(args)
  yield start + startCommand(command)

/** `command` in quotes on one line (`inQuotes`), as each command of a model. A command with more than `CommandChars`
  * units shows its start, with no character cut in two, and a note of the rest. So a long script in a command does not
  * fill the screen.
  */
private def startCommand(command: String): String =
  if command.length <= CommandChars then inQuotes(command)
  else
    val start = textPrefix(command, CommandChars)
    s"${inQuotes(start)} [${command.length - start.length} more characters]"

/** The words of a `ModelChanged` with `model` (CLI_SCREEN.md, 14.4): the new effort, or a change of the other options.
  */
private[cli] def changedText(model: ModelChoice): String =
  Effort.of(model).fold("The options of the model changed. The next step uses them.")(level =>
    s"The reasoning effort is now $level. The next step uses it."
  )

/** The words of a `ModelChanged` with `model` after the model `before` (docs/code-harness/PROVIDERS.md, 10, item 8):
  * the new pair when the provider or the model id changed, and else the words of a change of the options
  * (`changedText`). With no model before, as at the start of a view that shows a part of a journal, the words of the
  * options.
  */
private[cli] def changedText(before: Option[ModelChoice], model: ModelChoice): String =
  if before.exists(b => b.provider != model.provider || b.model != model.model) then
    s"The model is now ${model.fullName}. The next step uses it."
  else changedText(model)
