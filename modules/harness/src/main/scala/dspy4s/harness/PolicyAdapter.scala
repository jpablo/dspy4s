package dspy4s.harness

import dspy4s.adapters.contracts.{Adapter, AdapterInvocation, DelegatingAdapter, FormattedPrompt, ParsedOutput}
import dspy4s.core.contracts.{ConfigurationError, DspyError, DynamicValues, ParseError, RuntimeContext, RuntimeError}
import dspy4s.core.contracts.SignatureLayout
import dspy4s.lm.contracts.{LmOutput, MessageRole}
import dspy4s.programs.runtime.SettingsProgramRuntime
import zio.blocks.schema.DynamicValue

import scala.annotation.tailrec
import scala.util.matching.Regex

/** The adapter of a policy call (CODE_HARNESS_DESIGN.md, 9): the adapter `delegate`, with more rules for a reply that
  * does not follow the field format. First, `PolicyAdapter.apart` repairs the markers of the reply
  * (`MarkerAdapter.marked`): a marker at the end of a line, after other text, goes to a line of its own, a marker in
  * the middle of a line with a fence after it goes to a line of its own, and a near-marker becomes an exact marker, for
  * example `[[ ## completed ##]]` with no space before `]]`. Then `delegate` parses that reply. When the parse of
  * `delegate` gives a `ParseError`, the last rule reads the reply as a step (`PolicyAdapter.values`). When that rule
  * fits, its values are the result. Else the error of `delegate` stays. This adapter has no fallback, so a call makes
  * one model call: a reply that does not parse is the result of its step, and the next step tells the model (the choice
  * of 2026-12-03). In the live session de4b77a3, the JSON fallback call of the chat adapter lost the code of a step.
  * Each other member comes from `delegate`. The other leaves of the harness get only the repair of the markers
  * (`MarkerAdapter`), and they keep the fallback of `delegate`.
  *
  * The format of `delegate` gets one change: the fixed fields (`PolicyAdapter.Fixed`) come one time. The fields of the
  * session go to the end of the system message, and the memory goes to the start of the first user message. So the
  * endpoint can reuse the start of each request from its cache (`format`). A policy leaf with demos gets a
  * `ConfigurationError`, because a demo would be the first user message (finding 14 of the review of 2026-12-09).
  *
  * The rules give the fields of `PolicyStep`. After the parse, the call fills the reasoning field as for each reply:
  * with the native reasoning of the reply, else with the empty text. The adapters of DSPy have no such rules, so they
  * are in the harness, and only the policy call has them (`HarnessEffects.callPolicy`).
  */
private[harness] final case class PolicyAdapter(delegate: Adapter) extends DelegatingAdapter:

  override protected def wrap(next: Adapter): Adapter = PolicyAdapter(next)

  /** None: a policy reply that does not parse goes back to the model at the next step (CODE_HARNESS_DESIGN.md, 9). */
  override def fallback: Option[Adapter] = None

  /** The prompt of `delegate` for the inputs with no fixed field, with the fixed fields that are not empty
    * (docs/code-harness/PROMPT_PARTS.md, 4.4): the fields of the session (`SessionFields`) at the end of its system
    * message, after `FixedHeader`, and the memory at the start of its first user message (`withFixed`).
    *
    * The chat adapter leaves out an input field that the values do not have, when the field has no default value, and
    * the fixed fields of `PolicyInput` have none. The messages of the history hold no fixed field. So only the system
    * message and the first user message have a fixed field. The system message is the same in each request of a
    * session, and the system message and the steps of a turn are the same start of each request of the turn. The
    * endpoint can reuse that start from its cache. The system message still lists each field of the signature, because
    * the layout stays whole.
    *
    * The memory changes at each turn, so it is not in the system message (2026-12-09). The OpenAI endpoint of the live
    * sessions de4b77a3 and 0bac937d reused only a system message that it saw before: 144 of 144 requests with a new
    * system message had no cached token. With the memory at the end of the system message, the first step of each turn
    * had no cached token. An endpoint that reuses each start that it saw before, for example DeepSeek, gets the same
    * start as before: the system message, and then the memory and the steps of the turn.
    *
    * The rule of `PolicyAdapter.moved` before 2026-11-29 cut the fixed fields from the text of the last user message.
    * It had to match that text, and in the live sessions of 2026-11-15 and 2026-11-16, 17 requests did not match: a
    * memory with white space at its end kept each fixed field after the history. This rule does not read the text of
    * the delegate, so it holds for each request.
    *
    * An invocation with demos gives a `ConfigurationError` (`PolicyAdapter.demosRefused`), and no request goes out (the
    * review of 2026-12-09, finding 14). `withFixed` puts the memory at the start of the first user message. The chat
    * adapter puts the demos before the request, so the memory would go into the first demo. No code gives the policy
    * demos now. An optimizer can give a leaf demos, so the refusal makes the error visible.
    */
  override def format(invocation: AdapterInvocation)(using RuntimeContext): Either[DspyError, FormattedPrompt] =
    if invocation.demos.nonEmpty then Left(ConfigurationError(PolicyAdapter.demosRefused(invocation.demos.size)))
    else formatted(invocation)

  /** The prompt of `format` for an invocation with no demos. */
  private def formatted(invocation: AdapterInvocation)(using RuntimeContext): Either[DspyError, FormattedPrompt] =
    val fixed = PolicyAdapter.Fixed.flatMap(name => invocation.inputs.get(name).map(name -> _))
    val shown = fixed.filterNot((_, value) => DynamicValues.asString(value).contains(""))
    // A program call or an automatic turn can have no user request. Omit the field and its placeholder in that case.
    val layout =
      if invocation.inputs.get("userRequest").flatMap(DynamicValues.asString).exists(_.nonEmpty) then invocation.layout
      else invocation.layout.withInputFields(invocation.layout.inputFields.filterNot(_.name == "userRequest"))
    val rest    = invocation.copy(layout = layout, inputs = invocation.inputs.without(PolicyAdapter.Fixed.toSet))
    val session = shown.filter((name, _) => PolicyAdapter.SessionFields.contains(name))
    val memory  = shown.filterNot((name, _) => PolicyAdapter.SessionFields.contains(name))
    delegate.format(rest).map(prompt =>
      PolicyAdapter.withFixed(prompt, marked(invocation, session), marked(invocation, memory))
    )

  /** The marker form of the input fields `fields` of `invocation`, or an empty text for no field. */
  private def marked(invocation: AdapterInvocation, fields: Vector[(String, DynamicValue)]): String =
    if fields.isEmpty then ""
    else delegate.formatUserMessageContent(invocation.layout, DynamicValues.recordFromEntries(fields))

  /** The parse of `delegate`, with the reply after `PolicyAdapter.apart` (`MarkerAdapter.marked`). The names of `apart`
    * are the output fields of the whole layout and the end. The whole layout also has the reasoning field that a prompt
    * with native reasoning does not show, so the names are the names of a draft (`StepNames`).
    *
    * A reply that the provider cut at its token limit (`MarkerAdapter.cut`) gives a `ParseError`, also when its code
    * looks complete. The rules of `PolicyAdapter.values` do not read such a reply. The reply is the result of its step,
    * so its code does not run (CODE_HARNESS_DESIGN.md, 9). The error tells the model to write a shorter reply.
    */
  override def parse(invocation: AdapterInvocation, output: LmOutput)(using
      RuntimeContext
  ): Either[DspyError, ParsedOutput] =
    if MarkerAdapter.cut(output) then Left(ParseError("PolicyAdapter", PolicyAdapter.CutMessage, Some(output.text)))
    else
      val reply = MarkerAdapter.marked(invocation, output)
      delegate.parse(invocation, reply) match
        case Left(error: ParseError) =>
          PolicyAdapter.values(invocation.layout, reply.text).map(ParsedOutput(_)).toRight(error)
        case result => result

private[harness] object PolicyAdapter:

  /** The message of the parse error of a policy reply that the provider cut at its token limit. The model sees it at
    * the next step (`UnparsedNote`).
    */
  val CutMessage: String =
    "The provider cut this reply at its token limit, so the reply is not complete and its code did not run. " +
      "Write a shorter reply: a shorter text, and a shorter cell."

  /** The input fields that stay the same at each step: `task` and `apiReference` in a session, and `memory` in a turn.
    * They come one time (`format`).
    */
  val Fixed: Vector[String] = Vector("task", "apiReference", "memory")

  /** The fixed fields that stay the same in a session. They come at the end of the system message. The other fixed
    * field, `memory`, comes at the start of the first user message.
    */
  val SessionFields: Vector[String] = Vector("task", "apiReference")

  /** The text before the fields of the session in the system message. */
  val FixedHeader: String =
    "These fields come one time, and not in each message: task and apiReference come here and stay the same in this " +
      "session, and memory comes at the start of the first user message and stays the same in this turn."

  /** The message of the error of a policy leaf with `count` demos (`format`). It names the count, the cause and the
    * repair.
    */
  def demosRefused(count: Int): String =
    s"The policy takes no demos, and this policy leaf has $count. The memory goes at the start of the first user " +
      "message (PolicyAdapter.withFixed). The chat adapter puts the demos before the request, so a demo would get " +
      "the memory. Remove the demos of the policy leaf."

  /** `prompt` with `session` at the end of its first system message, after `FixedHeader`, and with `memory` at the
    * start of its first user message, with an empty line after it. A user message with no text gets `memory` as its
    * text. An empty text adds nothing. The chat adapter gives a system message and a user message for each prompt. A
    * prompt with no system message gets no `session`, and a prompt with no user message gets no `memory`.
    *
    * The assumption (the review of 2026-12-09, finding 14): the first user message is the request of the turn. That is
    * the first step of the history of the turn, or the current request when the history is empty. The chat adapter
    * gives the system message, then the demos, then the history, then the current request
    * (`ConversationHistory.messages`). So the assumption holds only for a prompt with no demos, and `format` refuses
    * demos before it calls this function. `withFixed` does not check the assumption: it reads only the roles.
    */
  def withFixed(prompt: FormattedPrompt, session: String, memory: String): FormattedPrompt =
    val system = prompt.messages.indexWhere(_.role == MessageRole.System)
    val user   = prompt.messages.indexWhere(_.role == MessageRole.User)
    val head   = Option.when(session.nonEmpty && system >= 0)(()).flatMap(_ => prompt.messages(system).text)
    val first  = head.fold(prompt.messages) { text =>
      prompt.messages.updated(system, prompt.messages(system).copy(text = Some(s"$text\n\n$FixedHeader\n\n$session")))
    }
    val both =
      if memory.isEmpty || user < 0 then first
      else
        val text = first(user).text.filter(_.nonEmpty).fold(memory)(rest => s"$memory\n\n$rest")
        first.updated(user, first(user).copy(text = Some(text)))
    prompt.copy(messages = both)

  /** `context` with its adapter in a `PolicyAdapter`. The adapter is the adapter of `context`, else a chat adapter, as
    * a predictor gets it (`SettingsProgramRuntime`).
    */
  def around(context: RuntimeContext): RuntimeContext =
    val adapter = PolicyAdapter(SettingsProgramRuntime.adapterOrChat(context))
    context.withServices(context.services.copy(adapter = Some(adapter)))

  /** The values of a reply that does not follow the field format, or none when no rule fits. The reply comes from
    * `apart` (`parse`), so a marker at the end of a line, after other text, is on a line of its own, and so is a marker
    * in the middle of a line with a fence after it. A near-marker of a field or of the end is an exact marker. The
    * marker `[[ ## completed ## ]]` ends the reply, as in the chat format. The rules:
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
    * had no text field. The live sessions 33594be9, 0bac937d and de4b77a3 of 2026-12-03 gave the rules of `apart`.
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
    * and so does a marker of `StepNames` in the middle of a line with a fence after it. A near-marker of `StepNames`
    * becomes an exact marker, as in `parse`. The reply ends at the marker of the end, and a last line with no line end
    * that can still become a marker or a fence waits (`settled`). With a marker, the text is the section of `text`,
    * else the reply before the first marker. With no marker, the text is the reply with no `scala` fence (`outside`).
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
    * fence. Else its end waits when it can still become a marker of `StepNames`, exact or near, also with a fence after
    * it (`unfinished`).
    */
  private def settled(reply: String): Vector[String] =
    val lines = apart(reply, StepNames).linesIterator.toVector
    val open  = !(reply.endsWith("\n") || reply.endsWith("\r"))
    val ready =
      if open && lines.lastOption.exists(_.strip.headOption.exists(c => c == '[' || c == '`')) then lines.init
      else if open then lines.dropRight(1) ++ lines.lastOption.map(unfinished)
      else lines
    ready.takeWhile(line => !marker(line).exists(_._1 == EndField))

  /** `line` up to the start of its end that can still become a marker of `StepNames`, else `line`. The marker can be
    * exact or near (`near`), for example `[[ ## co` or `[[ ## code ##]`. The model can still write the rest of that
    * marker after the text of a line, so that end waits, and no part of a marker shows. Such an end starts with `[`. A
    * marker with spaces or tabs and a part of a fence after it, for example `[[ ## code ## ]]` and two backquotes, also
    * waits, because it can still become a marker with a fence after it (`Fenced`).
    */
  private def unfinished(line: String): String =
    val from = line.indices.find(i => line(i) == '[' && opens(line.substring(i)))
    from.fold(line)(line.take)

  /** True when `rest` is a near-marker of a name of `StepNames` with an optional fence after it (`StepFenced`), or the
    * start of one. A match that fails at the end of `rest` (`hitEnd`) tells that more text can still give a match.
    */
  private def opens(rest: String): Boolean =
    val matcher = StepFenced.pattern.matcher(rest)
    matcher.matches() || matcher.hitEnd()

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

  /** The start and the end of a fence. `StepFenced` and `Fenced` read it, so it comes before them. */
  private val Fence = "```"

  /** The name of the marker that ends a reply in the chat format. */
  private[harness] val EndField = "completed"

  /** The names of the markers of a draft for `apart`: the output fields of `PolicyStep`, and the end. A draft has no
    * layout, so these names stand for the output fields of the layout of the policy (`DraftLaws`).
    */
  private[harness] val StepNames: Set[String] = Set(ReasoningField, TextField, CodeField, EndField)

  /** A marker of the chat format at the start of a line: `[[ ## name ## ]]`. The group is the name. This is the exact
    * marker. `apart` gives the exact marker for each near-marker of a field or of the end, where a marker counts.
    */
  private val Marker = """\[\[ ## (\w+) ## \]\]""".r

  /** The near-marker of the name `name`, as a regular expression: `[[`, `##`, the name, `##` and `]]`, with any count
    * of spaces or tabs between two parts, also none. Examples: `[[ ## completed ##]]`, `[[## code ## ]]` and
    * `[[ ##code## ]]`. An exact marker is also a near-marker. `name` is a regular expression.
    */
  private def near(name: String): String = raw"\[\[[ \t]*##[ \t]*$name[ \t]*##[ \t]*\]\]"

  /** A near-marker of any name. The group is the name. */
  private val Near: String = near("""(\w+)""")

  /** A near-marker of a name of `StepNames`, for a draft (`unfinished`). */
  private val StepMarker: Regex = near(StepNames.toVector.sorted.map(Regex.quote).mkString("(?:", "|", ")")).r

  /** A near-marker of a name of `StepNames`, with an optional fence after it as `Fenced` reads it: spaces or tabs, and
    * ```. For a draft (`unfinished`).
    */
  private val StepFenced: Regex = raw"$StepMarker(?:[ \t]*$Fence)?".r

  /** A near-marker at the end of a line, after a character that is not white space on that line. Spaces and tabs can
    * come between them and after the marker. A line ends at `\n`, at `\r` or at the end of the text, as for
    * `linesIterator`. The groups are the character with the spaces after it, the marker, and the name of the marker.
    */
  private val Glued = raw"""(\S[ \t]*)($Near)(?=[ \t]*(?:\r|\n|\z))""".r

  /** A near-marker in the middle of a line, with a fence right after it: after a character that is not white space on
    * that line, and before spaces or tabs and ```. The groups are the character with the spaces after it, the marker,
    * the name of the marker, and the spaces and the tabs after the marker.
    */
  private val Fenced = raw"""(\S[ \t]*)($Near)([ \t]*)(?=$Fence)""".r

  /** A near-marker at the start of a line, after spaces or tabs. A line starts at the start of the text, or after `\n`
    * or `\r`, as for `linesIterator`. The groups are the spaces and the tabs before the marker, and the name of the
    * marker.
    */
  private val Opening = raw"""(?<![^\r\n])([ \t]*)$Near""".r

  /** `reply` with the markers of the names of `names` in the form of the chat format, where a marker counts. Each other
    * character of `reply` stays. Three rules apply, in this order:
    *
    *   - A marker in the middle of a line, after other text on that line, with spaces or tabs and then ``` right after
    *     it, gets a line end before it and a line end after it (`Fenced`). The spaces and the tabs between the marker
    *     and the ``` stay on the line of the marker. So the marker is alone on its line, the text before it stays in
    *     the section before, and the fence starts the next line. The rule applies to an exact marker and to a
    *     near-marker (`near`).
    *   - A marker at the end of a line, after other text on that line, gets a line end before it (`Glued`). So the
    *     marker starts its section, as a marker on a line of its own does, and the text before it stays in the section
    *     before. Two such markers at the end of one line give two lines. The rule applies to an exact marker and to a
    *     near-marker.
    *   - A near-marker at the start of a line, after spaces or tabs, becomes the exact marker of its name (`exact`).
    *     The chat format finds an exact marker at the start of a line also with more text after it, so this rule does
    *     not read the rest of the line.
    *
    * A marker with other text before it and more text after it on its line stays a part of the text, when that text
    * after it does not start with ```. Examples are a string of a cell, `println("[[ ## completed ## ]]")` or
    * `println("[[ ## completed ##]]")`, and a marker with a word after it. A marker of another name also stays, exact
    * or near.
    *
    * The live session 33594be9 of 2026-12-03 gave the rule of `Glued`: the model wrote the markers of `code` and of the
    * end after the text of a line. The chat format finds a marker only at the start of a line, so the whole reply was
    * the text, and the step had no code. 1 of 432 stored replies had this form.
    *
    * The live session 0bac937d of 2026-12-03 gave the rule of `exact`: in 22 of 23 replies, the model wrote the marker
    * of the end as `[[ ## completed ##]]`, with no space before `]]`. The chat format finds only the exact marker, so
    * the field `code` held that line, the cell did not compile, and each turn ran to the limit of the steps.
    *
    * The live session de4b77a3 of 2026-12-03 (gpt-6-luna, effort high) gave the rule of `Fenced`: the model wrote the
    * marker `[[ ## code ## ]]` in the middle of the line of its text, with ```` ```scala ```` right after it. No other
    * rule saw that marker, so the parse failed, and the fallback call lost the code. A test of the rule on 533 stored
    * policy replies of 39 sessions changed only this one reply.
    */
  def apart(reply: String, names: Set[String]): String = glued(fenced(reply, names), names)

  /** `reply` with a line end before and after each marker of a name of `names` in the middle of a line, with a fence
    * after it (`Fenced`). The spaces and the tabs between the marker and the fence come before the second line end.
    */
  private def fenced(reply: String, names: Set[String]): String =
    Fenced.replaceAllIn(
      reply,
      m =>
        val moved = s"${m.group(1)}\n${m.group(2)}${m.group(4)}\n"
        Regex.quoteReplacement(if names(m.group(3)) then moved else m.matched)
    )

  /** `reply` with a line end before each marker of a name of `names` at the end of a line, after other text (`Glued`),
    * and then with each near-marker of a name of `names` at the start of a line as the exact marker (`exact`). A marker
    * that moves can leave another marker at the end of its line, so the rule of `Glued` applies again until no marker
    * moves.
    */
  @tailrec
  private def glued(reply: String, names: Set[String]): String =
    val moved = Glued.replaceAllIn(
      reply,
      m => Regex.quoteReplacement(if names.contains(m.group(3)) then s"${m.group(1)}\n${m.group(2)}" else m.matched)
    )
    if moved == reply then exact(reply, names) else glued(moved, names)

  /** `reply` with the exact marker of its name for each near-marker of a name of `names` at the start of a line. The
    * spaces and the tabs before the marker stay, and so does the rest of the line.
    */
  private def exact(reply: String, names: Set[String]): String =
    Opening.replaceAllIn(
      reply,
      m =>
        val name = m.group(2)
        Regex.quoteReplacement(if names.contains(name) then s"${m.group(1)}[[ ## $name ## ]]" else m.matched)
    )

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

/** The adapter of each other leaf of the harness that reads the chat format (CODE_HARNESS_DESIGN.md, 7.1 and 9): the
  * summary leaves `compress`, `merge` and `shorten` of the memory tree, the `goal` leaf, the `finisher` leaf and the
  * `subQuery` leaf. It is the adapter `delegate`, and its parse first repairs the markers of the reply with the rules
  * of `PolicyAdapter.apart` (`MarkerAdapter.marked`). Then `delegate` parses that reply. The fallback of `delegate`
  * gets the same rule (`DelegatingAdapter.wrap`). Each other member comes from `delegate`.
  *
  * The chat adapter is a port of DSPy, so it stays strict, and the harness has this rule. The live session de4b77a3 of
  * 2026-12-03 gave it: the replies of the summary leaves ended with `[[ ## completed ##]]`, with no space before `]]`.
  * The chat format finds only the exact marker, so that near-marker became a part of three lines of the memory, and
  * each later prompt showed them. This adapter does not read a reply with the rules of `PolicyAdapter.values`.
  *
  * The parse refuses a reply that the provider cut at its token limit. The metadata of such a reply has the
  * `finish_reason` "length". A cut reply can have all its fields and the end marker, but the text of a field can stop
  * too early. Thus each leaf gets a failed call, and the leaf keeps its rule for a failed call. The error is a
  * `RuntimeError` and not a `ParseError`, because a `ParseError` starts the JSON fallback call of the chat adapter
  * (`AdapterCall.run`). That call has the same token limit, so the provider cuts it too: in the live check of
  * 2026-12-08, each cut leaf call made two calls, and the provider cut both.
  */
private[harness] final case class MarkerAdapter(delegate: Adapter) extends DelegatingAdapter:

  override protected def wrap(next: Adapter): Adapter = MarkerAdapter(next)

  /** The parse of `delegate`, with the reply after `PolicyAdapter.apart` (`MarkerAdapter.marked`). A reply that the
    * provider cut at its token limit gives a `RuntimeError`, so the call makes no fallback call.
    */
  override def parse(invocation: AdapterInvocation, output: LmOutput)(using
      RuntimeContext
  ): Either[DspyError, ParsedOutput] =
    if MarkerAdapter.cut(output) then
      Left(RuntimeError("MarkerAdapter", MarkerAdapter.CutMessage))
    else delegate.parse(invocation, MarkerAdapter.marked(invocation, output))

private[harness] object MarkerAdapter:

  /** The message of the error of a reply that the provider cut at its token limit. The prefix summary finds it in the
    * error of a call, and it refuses the reply for good, because a new call has the same limit.
    */
  val CutMessage: String = "The provider cut the reply at its token limit."

  /** `output` with its text after `PolicyAdapter.apart`. The names of `apart` are the output fields of the whole layout
    * of `invocation` and the end. The whole layout of a policy call also has the reasoning field that a prompt with
    * native reasoning does not show.
    */
  def marked(invocation: AdapterInvocation, output: LmOutput): LmOutput =
    val names = invocation.fullLayout.outputFields.map(_.name).toSet + PolicyAdapter.EndField
    output.copy(text = PolicyAdapter.apart(output.text, names))

  /** True when the provider cut `output` at its token limit: its metadata has the `finish_reason` "length". */
  def cut(output: LmOutput): Boolean =
    DynamicValues.recordGet(output.metadata, "finish_reason").flatMap(DynamicValues.asString).contains("length")

  /** The context of a leaf call: `context` with its adapter in a `MarkerAdapter`. The adapter is the adapter of
    * `context`, else a chat adapter, as a predictor gets it (`SettingsProgramRuntime`).
    */
  def leafContext(context: RuntimeContext): RuntimeContext =
    val adapter = MarkerAdapter(SettingsProgramRuntime.adapterOrChat(context))
    context.withServices(context.services.copy(adapter = Some(adapter)))
