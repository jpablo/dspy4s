package dspy4s.harness

import dspy4s.adapters.contracts.{Adapter, AdapterInvocation, DelegatingAdapter, FormattedPrompt, ParsedOutput}
import dspy4s.core.contracts.{DspyError, DynamicValues, ParseError, RuntimeContext, SignatureLayout}
import dspy4s.lm.contracts.{LmOutput, MessageRole}
import dspy4s.programs.runtime.SettingsProgramRuntime
import zio.blocks.schema.DynamicValue

import scala.annotation.tailrec
import scala.util.matching.Regex

/** The adapter of a policy call (CODE_HARNESS_DESIGN.md, 9): the adapter `delegate`, with two more rules for a reply
  * that does not follow the field format. First, a marker at the end of a line, after other text, goes to a line of its
  * own (`PolicyAdapter.apart`), and `delegate` parses that reply. Then, when the parse of `delegate` gives a
  * `ParseError`, the second rule reads the reply as a step (`PolicyAdapter.values`). When the rule fits, its values are
  * the result, so the call needs no fallback and no second model call. Else the error of `delegate` stays. The fallback
  * of `delegate` gets the same rules (`DelegatingAdapter.wrap`). Each other member comes from `delegate`.
  *
  * The format of `delegate` gets one change: the fixed fields (`PolicyAdapter.Fixed`) go to the end of the system
  * message, so the endpoint can reuse the start of each request of a turn from its cache (`format`).
  *
  * The rules give the fields of `PolicyStep`. After the parse, the call fills the reasoning field as for each reply:
  * with the native reasoning of the reply, else with the empty text. The adapters of DSPy have no such rules, so they
  * are in the harness, and only the policy call has them (`HarnessEffects.callPolicy`).
  */
private[harness] final case class PolicyAdapter(delegate: Adapter) extends DelegatingAdapter:

  override protected def wrap(next: Adapter): Adapter = PolicyAdapter(next)

  /** The prompt of `delegate` for the inputs with no fixed field, with the fixed fields that are not empty at the end
    * of its system message, after `FixedHeader` (docs/code-harness/PROMPT_PARTS.md, 4.4).
    *
    * The chat adapter leaves out an input field that the values do not have, when the field has no default value, and
    * the fields of `PolicyInput` have none. The messages of the history hold no fixed field. So no message but the
    * system message has a fixed field, and the system message and the steps of a turn are the same start of each
    * request of the turn. The endpoint can reuse that start from its cache. The system message still lists each field
    * of the signature, because the layout stays whole.
    *
    * The rule of `PolicyAdapter.moved` before 2026-11-29 cut the fixed fields from the text of the last user message.
    * It had to match that text, and in the live sessions of 2026-11-15 and 2026-11-16, 17 requests did not match: a
    * memory with white space at its end kept each fixed field after the history. This rule does not read the text of
    * the delegate, so it holds for each request.
    */
  override def format(invocation: AdapterInvocation)(using RuntimeContext): Either[DspyError, FormattedPrompt] =
    val fixed = PolicyAdapter.Fixed.flatMap(name => invocation.inputs.get(name).map(name -> _))
    val shown = fixed.filterNot((_, value) => DynamicValues.asString(value).contains(""))
    val rest  = invocation.copy(inputs = invocation.inputs.without(PolicyAdapter.Fixed.toSet))
    delegate.format(rest).map(prompt => PolicyAdapter.withFixed(prompt, marked(invocation, shown)))

  /** The marker form of the input fields `fields` of `invocation`, or an empty text for no field. */
  private def marked(invocation: AdapterInvocation, fields: Vector[(String, DynamicValue)]): String =
    if fields.isEmpty then ""
    else delegate.formatUserMessageContent(invocation.layout, DynamicValues.recordFromEntries(fields))

  /** The parse of `delegate`, with the reply after `PolicyAdapter.apart`. The names of `apart` are the output fields of
    * the whole layout and the end. The whole layout also has the reasoning field that a prompt with native reasoning
    * does not show, so the names are the names of a draft (`StepNames`).
    */
  override def parse(invocation: AdapterInvocation, output: LmOutput)(using
      RuntimeContext
  ): Either[DspyError, ParsedOutput] =
    val names = invocation.fullLayout.outputFields.map(_.name).toSet + PolicyAdapter.EndField
    val reply = output.copy(text = PolicyAdapter.apart(output.text, names))
    delegate.parse(invocation, reply) match
      case Left(error: ParseError) =>
        PolicyAdapter.values(invocation.layout, reply.text).map(ParsedOutput(_)).toRight(error)
      case result => result

private[harness] object PolicyAdapter:

  /** The input fields that stay the same at each step: `task` and `apiReference` in a session, and `memory` in a turn.
    * They come one time, at the end of the system message (`format`).
    */
  val Fixed: Vector[String] = Vector("task", "apiReference", "memory")

  /** The text before the fixed fields in the system message. */
  val FixedHeader: String =
    "These fields come here one time, and not in each message: task and apiReference stay the same in this session, " +
      "and memory stays the same in this turn."

  /** `prompt` with `shown` at the end of its first system message, after `FixedHeader`. An empty `shown`, or a prompt
    * with no system message, gives `prompt` as it is.
    */
  def withFixed(prompt: FormattedPrompt, shown: String): FormattedPrompt =
    val first = prompt.messages.indexWhere(_.role == MessageRole.System)
    val head  = Option.when(shown.nonEmpty && first >= 0)(()).flatMap(_ => prompt.messages(first).text)
    head.fold(prompt) { system =>
      val message = prompt.messages(first).copy(text = Some(s"$system\n\n$FixedHeader\n\n$shown"))
      prompt.copy(messages = prompt.messages.updated(first, message))
    }

  /** `context` with its adapter in a `PolicyAdapter`. The adapter is the adapter of `context`, else a chat adapter, as
    * a predictor gets it (`SettingsProgramRuntime`).
    */
  def around(context: RuntimeContext): RuntimeContext =
    val adapter = PolicyAdapter(SettingsProgramRuntime.adapterOrChat(context))
    context.withServices(context.services.copy(adapter = Some(adapter)))

  /** The values of a reply that does not follow the field format, or none when no rule fits. The reply comes from
    * `apart` (`parse`), so a marker at the end of a line, after other text, is on a line of its own. The marker
    * `[[ ## completed ## ]]` ends the reply, as in the chat format. The rules:
    *
    *   - A reply with a field marker for `code`: the text is the section of `text`, else the reply before the first
    *     marker. Each other field of `layout` takes its section, as in the chat format. The prompt of a model with no
    *     native reasoning asks for a section of `reasoning`, but a reply with no such section also fits (2026-12-03).
    *   - A reply with no field markers and exactly one ```` ```scala ```` fence: the text is the reply with no such
    *     fence, and the code is the code in the fence. A fence has ``` and an optional word for the language on its
    *     first line, and ``` on its last line (`blocks`).
    *   - A reply with no field markers and no ```` ```scala ```` fence: the whole reply is the text, with no code. A
    *     fence of another language, or with no language, is a part of the text, for example an example of a shell
    *     command in a reply. An empty text fits no rule.
    *
    * Each other reply fits no rule: a reply with two ```` ```scala ```` fences, because the harness cannot know which
    * fence is the cell, and a reply with a fence that does not end. Each text has no white space at its two ends. The
    * live session of 2026-11-11 gave these rules: at the first step, 25 of 30 replies of a model with native reasoning
    * had no text field. The live session of 2026-12-03 gave the rule of `apart`.
    */
  def values(layout: SignatureLayout, reply: String): Option[DynamicValue.Record] =
    val lines = reply.linesIterator.toVector.takeWhile(line => !marker(line).exists(_._1 == EndField))
    val first = lines.indexWhere(line => marker(line).isDefined)
    if first >= 0 then
      val found = sections(lines.drop(first))
      Option.when(found.contains(CodeField))(
        record(layout, found.getOrElse(TextField, joined(lines.take(first))), found)
      )
    else
      blocks(lines).flatMap(_.filter(_.language == CellLanguage) match
        case Vector() =>
          val text = joined(lines)
          Option.when(text.nonEmpty)(record(layout, text, Map.empty))
        case Vector(cell) =>
          val code = lines.slice(cell.open + 1, cell.close).mkString("\n")
          val text = Vector(joined(lines.take(cell.open)), joined(lines.drop(cell.close + 1))).filter(_.nonEmpty)
          Some(record(layout, text.mkString("\n\n"), Map(CodeField -> code)))
        case _ => None)

  /** The text of the step of a reply so far (CLI_SCREEN.md, 13), with the rules of `apart`, of `values` and of the chat
    * format (`Draft.text`). A marker of `StepNames` at the end of a line, after other text, goes to a line of its own,
    * as in `parse`. The reply ends at the marker of the end, and a last line with no line end that can still become a
    * marker or a fence waits (`settled`). With a marker, the text is the section of `text`, else the reply before the
    * first marker. With no marker, the text is the reply with no `scala` fence (`outside`).
    */
  def textSoFar(reply: String): String =
    val lines = settled(reply)
    val first = lines.indexWhere(line => marker(line).isDefined)
    if first >= 0 then sections(lines.drop(first)).getOrElse(TextField, joined(lines.take(first)))
    else outside(lines)

  /** The section of `reasoning` of a reply so far, or the empty text when the reply has no such section. */
  def reasoningSoFar(reply: String): String =
    val lines = settled(reply)
    val first = lines.indexWhere(line => marker(line).isDefined)
    if first < 0 then "" else sections(lines.drop(first)).getOrElse(ReasoningField, "")

  /** The lines of a reply so far after `apart`, up to the marker of the end. A last line with no line end waits when
    * its first character that is not white space is `[` or a backquote, because it can still become a marker or a
    * fence. Else its end waits when it can still become a marker of `StepNames` (`unfinished`).
    */
  private def settled(reply: String): Vector[String] =
    val lines = apart(reply, StepNames).linesIterator.toVector
    val open  = !(reply.endsWith("\n") || reply.endsWith("\r"))
    val ready =
      if open && lines.lastOption.exists(_.strip.headOption.exists(c => c == '[' || c == '`')) then lines.init
      else if open then lines.dropRight(1) ++ lines.lastOption.map(unfinished)
      else lines
    ready.takeWhile(line => !marker(line).exists(_._1 == EndField))

  /** `line` up to the start of its end that can still become a marker of `StepNames`, else `line`. The model can still
    * write the rest of that marker after the text of a line, so that end waits, and no part of a marker shows.
    */
  private def unfinished(line: String): String =
    val from = (math.max(0, line.length - Longest) until line.length).find { i =>
      val rest = line.substring(i)
      Starts.exists(_.startsWith(rest))
    }
    from.fold(line)(line.take)

  /** The text of `lines` with no marker: each part outside a `scala` fence, with an empty line between two parts. A
    * fence of another language is a part of the text. A `scala` fence that does not end hides the rest. A fence starts
    * and ends as in `blocks`. For a reply with one `scala` fence, this is the text of `values`.
    */
  private def outside(lines: Vector[String]): String =
    val (parts, _) = lines.foldLeft((Vector(Vector.empty[String]), Option.empty[String])) {
      case ((parts, None), line) if line.strip.startsWith(Fence) =>
        val language = line.strip.drop(Fence.length).strip.takeWhile(!_.isWhitespace)
        if language == CellLanguage then (parts :+ Vector.empty, Some(language))
        else (parts.init :+ (parts.last :+ line), Some(language))
      case ((parts, None), line)           => (parts.init :+ (parts.last :+ line), None)
      case ((parts, Some(language)), line) =>
        val kept = if language == CellLanguage then parts else parts.init :+ (parts.last :+ line)
        (kept, Option.when(line.strip != Fence)(language))
    }
    parts.map(joined).filter(_.nonEmpty).mkString("\n\n")

  private val TextField      = "text"
  private val CodeField      = "code"
  private val ReasoningField = "reasoning"

  /** The name of the marker that ends a reply in the chat format. */
  private val EndField = "completed"

  /** The names of the markers of a draft for `apart`: the output fields of `PolicyStep`, and the end. A draft has no
    * layout, so these names stand for the output fields of the layout of the policy (`DraftLaws`).
    */
  private[harness] val StepNames: Set[String] = Set(ReasoningField, TextField, CodeField, EndField)

  /** The markers of `StepNames`, and the length of the longest one. */
  private val Starts: Set[String] = StepNames.map(name => s"[[ ## $name ## ]]")
  private val Longest: Int        = Starts.map(_.length).max

  /** A marker of the chat format at the start of a line: `[[ ## name ## ]]`. The group is the name. */
  private val Marker = """\[\[ ## (\w+) ## \]\]""".r

  /** A marker at the end of a line, after a character that is not white space on that line. Spaces and tabs can come
    * between them and after the marker. A line ends at `\n`, at `\r` or at the end of the text, as for `linesIterator`.
    * The groups are the character with the spaces after it, the marker, and the name of the marker.
    */
  private val Glued = """(\S[ \t]*)(\[\[ ## (\w+) ## \]\])(?=[ \t]*(?:\r|\n|\z))""".r

  /** `reply` with a line end before each marker of a name of `names` at the end of a line, after other text on that
    * line. So the marker starts its section, as a marker on a line of its own does, and the text before it stays in the
    * section before. A marker with more text after it on its line stays a part of the text, for example in a string of
    * a cell: `println("[[ ## completed ## ]]")`. A marker of another name also stays. Two such markers at the end of
    * one line give two lines. Each other character of `reply` stays.
    *
    * The live session 33594be9 of 2026-12-03 gave this rule: the model wrote the markers of `code` and of the end after
    * the text of a line. The chat format finds a marker only at the start of a line, so the whole reply was the text,
    * and the step had no code. 1 of 432 stored replies had this form.
    */
  @tailrec
  def apart(reply: String, names: Set[String]): String =
    val moved = Glued.replaceAllIn(
      reply,
      m => Regex.quoteReplacement(if names.contains(m.group(3)) then s"${m.group(1)}\n${m.group(2)}" else m.matched)
    )
    if moved == reply then reply else apart(moved, names)

  private val Fence = "```"

  /** The language of the one fence that is a cell. */
  private val CellLanguage = "scala"

  /** A fence of a reply: the index of its first line and of its last line, and the word for its language, or the empty
    * text.
    */
  private final case class Block(open: Int, close: Int, language: String)

  /** The fences of `lines`, in their order, or none when a fence does not end. Outside a fence, a line that starts with
    * ``` starts a fence, and the first word after the ``` is its language. In a fence, only a line of ``` ends it, so a
    * line with ``` and a word is a part of the fence, as in Markdown.
    */
  private def blocks(lines: Vector[String]): Option[Vector[Block]] =
    val (done, open) = lines.indices.foldLeft((Vector.empty[Block], Option.empty[(Int, String)])) {
      case ((done, None), i) if lines(i).strip.startsWith(Fence) =>
        (done, Some(i -> lines(i).strip.drop(Fence.length).strip.takeWhile(!_.isWhitespace)))
      case ((done, Some((start, language))), i) if lines(i).strip == Fence => (done :+ Block(start, i, language), None)
      case (state, _)                                                      => state
    }
    Option.when(open.isEmpty)(done)

  /** The name of the marker at the start of `line`, and the rest of the line, or none. */
  private def marker(line: String): Option[(String, String)] =
    val stripped = line.strip
    Marker.findPrefixMatchOf(stripped).map(m => (m.group(1), stripped.substring(m.end).strip))

  /** The text of each section of `lines`, by the name of its marker. The first line of `lines` is a marker. A section
    * has the rest of the line of its marker and the lines up to the next marker. The first section of a name wins, as
    * in the chat format.
    */
  private def sections(lines: Vector[String]): Map[String, String] =
    val parts = lines.foldLeft(Vector.empty[(String, Vector[String])]) { (done, line) =>
      marker(line) match
        case Some((name, rest)) => done :+ (name -> Vector(rest))
        case None               => done.lastOption.fold(done)((name, body) => done.init :+ (name -> (body :+ line)))
    }
    parts.distinctBy(_._1).map((name, body) => name -> joined(body)).toMap

  private def joined(lines: Vector[String]): String = lines.mkString("\n").strip

  /** The values of the output fields of `layout`: `text`, and the text of `found` for each other field. An optional
    * field with no text is null, as in the chat format. A field with no text that is not optional has no value, so the
    * call fills a reasoning field.
    */
  private def record(layout: SignatureLayout, text: String, found: Map[String, String]): DynamicValue.Record =
    DynamicValues.recordFromEntries(layout.outputFields.flatMap { field =>
      if field.name == TextField then Some(field.name -> DynamicValues.string(text))
      else
        found.get(field.name) match
          case Some(value)            => Some(field.name -> DynamicValues.string(value))
          case None if field.optional => Some(field.name -> DynamicValue.Null)
          case None                   => None
    })
