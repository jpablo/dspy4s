package dspy4s.harness

import dspy4s.core.contracts.{DspyError, DynamicValues, History, Reflects, RuntimeContext}
import dspy4s.core.prompt.Code
import dspy4s.harness.guest.StrategyName
import dspy4s.harness.kernel.{
  ArgMatch, Entry, GuardRule, Logged, SessionState, Source, TurnKind, TurnOutcome, foldedPrefix
}
import dspy4s.signatures.Shape
import zio.blocks.schema.{DynamicValue, Schema}
import zio.blocks.schema.json.Json

import scala.annotation.tailrec

/** The window strategy (CODE_HARNESS_DESIGN.md, 7): no derived data, and the steps of the open turn that fit the
  * budget, oldest first. The last step is always in it, and a long observation, text or code is cut with no LM call
  * (cheap steps first), with a note of the rest. A child and a rollout use it.
  *
  * The budget counts characters, so the projection needs no tokenizer. With the tail of a work session (`withTail`), a
  * text of a chat with a count takes its tokens at the ratio of the measure of the tail (`TokenMeasure.budgetChars`,
  * CODE_HARNESS_CONTEXT.md, 8.5, D6). So dense text takes the room of its tokens, and the budget holds at most the
  * tokens that the limit of the tail keeps for it.
  *
  * The projection of a step:
  *   - the status of the state after the journal, with the times of the open turn (`TurnTimes`);
  *   - the observation: the output of the last cell of the open turn, its start and its end in half of the budget;
  *   - the history: one message for each earlier step with an `Acted` or an `Unparsed`. A message holds the input field
  *     `observation`, the output before that step and the messages that the step heard, and the output fields `text`
  *     and `code` of the step. Each of the three has about an eighth of the budget (`fieldChars`), so the last step
  *     fits when the status is short (9). An output keeps its start and its end, and the messages that the step heard
  *     stay apart from it (`seen`). The output field `reasoning` is empty.
  *   - the relation of these sizes to the limit of a cell output is in the doc of `HarnessLimits`.
  *   - a step whose reply did not parse (`Unparsed`, 9): its message has the text of `UnparsedNote.placeholder` and no
  *     code, and its output is the note of `UnparsedNote.text`, with no time note. So the next step sees that note in
  *     its observation, and a later step sees it in the history, as the output of a cell.
  *   - the choice of the messages: the messages that fit the rest of the budget stay, oldest first. The newest step
  *     comes first. In a chat, each step that heard a message comes next, newest first, so a long turn keeps the
  *     question of the person (`chat`). Then the other steps come, newest first, until one does not fit. So, of the
  *     other steps, the oldest go first.
  *
  * The output of each cell ends with its time on its own line, for example `The cell took 12.3 s.` (`cellNote`). The
  * time of a cell is the time of its `Observed` minus the time of its `Acted`. The note comes after the cut of the
  * output, so a cut does not remove it, in the observation and in each message. A cell with no `Observed`, for example
  * after a stop, has no output and no note. The times come from the journal alone, so the projection stays a pure
  * function of the journal. In session 00429ec8 (2026-11-11), the model saw no times, so it gave a false reason for a
  * slow turn.
  */
object Window extends ContextStrategy:
  type D = Unit

  val name: StrategyName = StrategyName.Window

  def empty: Unit = ()

  def update(journal: Vector[Logged], d: Unit)(using RuntimeContext): Either[DspyError, Unit] = Right(())

  def project(journal: Vector[Logged], d: Unit, budget: Int): Projection = projection(journal, budget, earlier = true)

  /** The window strategy with the tail of `tail` (the choice of 2026-12-08, CODE_HARNESS_CONTEXT.md, 8.4): the newest
    * turns of a chat that ended come in full, with the cuts of the old outputs of step 2 (`Tail.fold`), as in the
    * memory tree and the prefix summary. The turns before the tail keep the short form of `chat`, while they fit the
    * budget. So the three strategies differ only in what takes the place of the turns that leave the tail. A limit of
    * no characters gives the window with no tail. The tail takes its own room, on top of the budget. Each text of the
    * projection takes its room in the budget with the measure of the limit (`TokenMeasure.budgetChars`, 8.5, D6), also
    * with no tail.
    */
  def withTail(tail: () => TailLimit): ContextStrategy =
    new ContextStrategy:
      type D = Unit
      val name: StrategyName                                                                      = StrategyName.Window
      def empty: Unit                                                                             = ()
      def update(journal: Vector[Logged], d: Unit)(using RuntimeContext): Either[DspyError, Unit] = Right(())
      def project(journal: Vector[Logged], d: Unit, budget: Int): Projection                      =
        projection(journal, budget, earlier = true, tail())
      override def maxSize(budget: Int): Int = budget + tail().chars

  /** The projection of `journal` in `budget`, with the earlier turns of a chat when `earlier` is true, and the turns of
    * the tail of `tail` in full. A chat and a program call get the same status, with the times of the open turn.
    */
  private def projection(
      journal: Vector[Logged],
      budget : Int,
      earlier: Boolean,
      tail   : TailLimit = TailLimit.none
  ): Projection =
    val now    = foldedPrefix(journal)
    val status = Status.of(now, journal).render + hostApprovals(now, fieldChars(budget))
    if now.config.kind == TurnKind.Chat then chat(journal, status, budget, earlier, tail)
    else program(journal, status, budget)

  /** The commands that the person can use to approve host calls. The current state gives the latest number for each
    * call. Keep each approval command whole, even when the budget leaves room for only the most recent one.
    */
  private def hostApprovals(state: SessionState, room: Int): String =
    val pending = state.pendingNumbers.iterator.collect {
      case (rule, number) if rule.op == GuardRule.HostExecOp =>
        val command = rule.args match
          case ArgMatch.Exact(Json.Object(fields)) =>
            fields.iterator.collectFirst { case ("command", text: Json.String) => text.print }
          case _ => None
        val description = command.fold("")(text => s" for ${ends(text, 160, _ => "…")}")
        number -> s"\n- `/allow $number once`$description"
    }.toVector.sortBy(_._1).map(_._2)
    val heading = "\nThese host commands wait for approval."
    pending.lastOption.fold("") { last =>
      val visible = newest(pending, (room - heading.length).max(last.length))(_.length)
      heading + visible.mkString
    }

  /** The projection of a program call: the steps of its one turn. The task of the policy holds the input. */
  private def program(journal: Vector[Logged], status: String, budget: Int): Projection =
    val steps       = openTurn(journal).filter(_.acted)
    val observation = seen(steps.flatMap(_.cell).lastOption, Vector.empty, budget / 2)
    // The observation before step k is the output of step k - 1.
    val before   = None +: steps.map(_.cell)
    val max      = fieldChars(budget)
    val messages = steps.zipWithIndex.map { (step, k) =>
      message(seen(before(k), Vector.empty, max), step.text, step.code, max)
    }
    Projection(
      status,
      observation,
      History(newest(messages, budget - status.length - observation.length)(Projection.text))
    )

  /** The most characters of one field of a message of the history with `budget`: an eighth of the budget. An output of
    * an earlier step and the messages that the step heard share the field `observation` (`seen`).
    */
  def fieldChars(budget: Int): Int = budget / 8

  /** The first `max` characters of `text`, and a note with the number of characters that the cut removed. A text of
    * `max` characters or less stays as it is.
    */
  def cut(text: String, max: Int): String =
    if text.length <= max then text
    else
      // The text goes to a model, so the cut keeps each character whole.
      val kept = textPrefix(text, max)
      kept +
        s"\n[${text.length - kept.length} more characters were cut. Print a smaller part of the value to see them.]"

  /** The start and end of a cell's output, with the cut notice inside the preview budget. */
  private[harness] def cellPreview(text: String, max: Int, cell: Long, commands: Vector[String]): String =
    if text.length <= max then text
    else if max <= 0 then ""
    else
      val directlyPrinted = commands match
        case Vector(output) if output.trim == text => Some(output)
        case _                                     => None
      def notice(omitted: Int, from: Int): String =
        val recovery = commands.size match
          case 0     => "Print a smaller part of the value to see them."
          case 1     => s"Read saved command output with println(execOutput($cell, $from, 20))."
          case count => s"Read saved command output with println(execOutput($cell, 1, 20, command = 1)). " +
              s"Choose command 1 to $count in call order."
        s"\n[$omitted characters were cut from the middle. $recovery]\n"
      val noticeSize = notice(text.length, directlyPrinted.fold(1)(_.length)).length
      val showNotice = noticeSize + 2 <= max
      val room       = max - (if showNotice then noticeSize else 1)
      val start      = textPrefix(text, room / 2)
      val end        = textSuffix(text, room - room / 2)
      val gap        =
        if !showNotice then "…"
        else
          val from = directlyPrinted.fold(1) { output =>
            val before = output.take(output.indexOf(text) + start.length)
            before.linesIterator.size +
              (if before.isEmpty || before.endsWith("\n") || before.endsWith("\r") then 1 else 0)
          }
          notice(text.length - start.length - end.length, from)
      start + gap + end

  /** The note of the time of a cell, for example `The cell took 12.3 s.` (`TurnTimes.seconds`). */
  def cellNote(millis: Long): String = s"The cell took ${TurnTimes.seconds(millis)} s."

  /** The start and the end of `text` in at most `max` characters, with the text `note(n)` between them, where `n` is
    * the number of characters that the cut removed. A text of `max` characters or less stays as it is. When the note
    * does not fit, `…` takes its place, and `max` of 0 or less gives an empty text.
    */
  def ends(text: String, max: Int, note: Int => String): String =
    if text.length <= max then text
    else if max <= 0 then ""
    else
      // The note of the whole text is at least as long as the note of the cut, so the result fits `max`.
      val showNote = note(text.length).length + 2 <= max
      val room     = max - (if showNote then note(text.length).length else 1)
      val start    = textPrefix(text, room / 2)
      val end      = textSuffix(text, room - room / 2)
      start + (if showNote then note(text.length - start.length - end.length) else "…") + end

  /** The output of a cell, or the note of a failed reply, in at most `max` characters: its start and its end (`ends`),
    * as the preview of an output keeps them (`cellPreview`). The note of the cut names `zoom` with the reference `ref`
    * of the output in the memory log, when the output has one.
    */
  private[harness] def outputCut(output: String, max: Int, ref: Option[Long]): String =
    val how = ref.fold("Print a smaller part of the value to see them.")(i => s"zoom(\"0.$i\") reads the whole output.")
    ends(output, max, omitted => s"\n[$omitted characters were cut from the middle. $how]\n")

  /** The text that the model sees of `cell` and of the texts `after` it, in about `max` characters: the output of the
    * cell, its time note, and the texts after it, each part on its own lines (CODE_HARNESS_CONTEXT.md, 8.1, rule 4: a
    * cell stays with its output). The output and the texts after it are cut apart, so a long output does not remove a
    * message that the step heard after the cell (the review of 2026-12-09, finding 2). Each of the two keeps at least
    * half of `max` when it needs it, and one gets the room that the other leaves. The output keeps its start and its
    * end (`outputCut`). The texts after it keep their start, with a note of the cut (`cut`). The time note is not in
    * `max`, so a cut does not remove it. An empty output gives only the time note, and a failed reply has no time note.
    */
  private def seen(cell: Option[Cell | FailedReply], after: Vector[String], max: Int): String =
    val (output, ref, time) = cell match
      case None                          => ("", None, None)
      case Some(FailedReply(note))       => (note, None, None)
      case Some(Cell(output, took, ref)) => (output, ref, Some(cellNote(took)))
    val heard     = after.mkString("\n")
    val heardRoom = max - output.length.min(max / 2)
    val kept      = outputCut(output, max - heard.length.min(heardRoom), ref)
    (Vector(kept) ++ time.toVector :+ cut(heard, heardRoom)).filter(_.nonEmpty).mkString("\n")

  /** The projection of a chat (phase 7). The messages that a step sees come before its observation, and each earlier
    * turn is one message of the history before the steps of the open turn:
    *
    *   - Each step gets the person's messages for the open turn in the userRequest field. The observation contains the
    *     latest cell output, its time, and new messages from other sources. The history labels messages at the step
    *     that heard them.
    *   - The first step after a new activation has the note of the lost names (`NewReplNote.afterActivation`) in its
    *     observation, before its messages. Only the observation of that step holds the note. A program call has one
    *     activation, so its projection has no such note.
    *   - The first step of a turn whose start cleared one or more pending calls has the note of the refused calls
    *     (`RefusedCallNote.afterTurnStart`) in its observation, after the note of the lost names and before its
    *     messages. Only the observation of that step holds the note. The memory tree uses this projection for the open
    *     turn (`openTurn`), so it gets the note too.
    *   - An earlier turn is a message whose observation holds all its messages, and whose text is its reply: the text
    *     of `Replied`, or the text of the report of another outcome (`TurnOutcome.report`) and then the last text of
    *     the turn. So the model reads the outcome in words, and not as a Scala value.
    *   - The history holds the messages that fit the rest of the budget, in the order of the journal, oldest first. The
    *     message of the newest step comes first. Then the message of each step that heard a message comes, newest
    *     first: from the person, another session or the harness. Then the other steps and the earlier turns come,
    *     newest first, until one does not fit. So the oldest turns go first, and the messages of the open turn go last.
    *   - When the whole message of a step that heard a message does not fit, its short form comes in its place. The
    *     observation of the short form has a note in place of the output of the cell (`leftOutNote`), then the time
    *     note and the messages of the step. A step that fits in neither form stays out, but an older step that fits
    *     comes. So when the messages of the open turn alone do not fit, the newest messages stay.
    *   - In a live run of 2026-11-19, a turn ran 9 steps with large outputs. The question of the person was in the
    *     first step, and it went out of the history at step 8. The model then answered only 7 of its 10 questions.
    *   - The status, the observation, the request and each message take their room in the budget with the measure of
    *     `tail` (`TokenMeasure.budgetChars`): a text with a count takes the larger of its characters and its tokens at
    *     the ratio, and each other text its characters. With no counts, each text takes its characters. In the live
    *     check of 2026-12-10 (CODE_HARNESS_CONTEXT.md, 8.5, case 2), old turns of Yi text took 40,000 characters, but
    *     about 107,000 tokens.
    */
  private def chat(
      journal: Vector[Logged],
      status : String,
      budget : Int,
      earlier: Boolean,
      tail   : TailLimit
  ): Projection =
    val (turns, open) = chatTurns(journal)
    // The turns from `start.first` on are the tail: they come in full, in their own room (the choice of 2026-12-08).
    val start =
      if earlier && tail.tokens > 0 then Tail.fold(turnSizes(journal, tail), tail) else TailStart(turns.size, 0)
    val tailMessages = turnMessages(journal, start.first, fieldChars(budget), start.cut)
    val acted        = open.filter(_.acted)
    val current      = open.lastOption.filterNot(_.acted)
    val heardNow     = current.toVector.flatMap(_.messages.filterNot(_.from == Source.User).map(quoted))
    val notes        = (NewReplNote.afterActivation(journal) ++ RefusedCallNote.afterTurnStart(journal)).toVector
    val observation  = seen(acted.flatMap(_.cell).lastOption, notes ++ heardNow, budget / 2)
    val before       = None +: acted.map(_.cell)
    val max          = fieldChars(budget)
    // A text with a count takes its tokens at the ratio (CODE_HARNESS_CONTEXT.md, 8.5, D6).
    val measure = tail.measure
    val room    = (budget - measure.budgetChars(status) - measure.budgetChars(observation)).max(0)
    // Allow a new user message as much room as the first observation had. Bound repeats like a history field.
    val requestLimit = if current.exists(_.messages.exists(_.from == Source.User)) then budget / 2 else max
    val request      = userRequest(open, requestLimit.min(room))
    val turnParts    =
      if !earlier then Vector.empty
      else
        turns.take(start.first).zipWithIndex.map { (turn, i) =>
          // A turn with cells shows no cell, so a note says how to find them (CODE_HARNESS_CONTEXT.md, 8.4, step 4).
          val note = Option.when(turn.steps.exists(_.code.nonEmpty))(leftOutCells(turn)).toVector
          Part(i, heard = false, message(seen(None, turn.heard ++ note, max), turn.reply, None, max), None)
        }
    val stepParts = acted.zipWithIndex.map { (step, k) =>
      val whole = message(seen(before(k), step.heard, max), step.text, step.code, max)
      // The short form has a note in place of the output of the cell, and keeps the messages that the step heard. The
      // note of a reply that did not parse is short, so it has no short form.
      val short =
        before(k).collect { case cell: Cell if step.heard.nonEmpty && cell.output.nonEmpty => cell }.map { cell =>
          val noted = cell.copy(output = leftOutNote(cell.output.length))
          message(seen(Some(noted), step.heard, max), step.text, step.code, max)
        }
      Part(turnParts.size + k, step.heard.nonEmpty, whole, short)
    }
    val chosen  = fitted(turnParts, stepParts, room - measure.budgetChars(request), measure)
    val history = chosen.filter(_._1 < turnParts.size).map(_._2) ++ tailMessages ++
      chosen.filter(_._1 >= turnParts.size).map(_._2)
    Projection(status, observation, History(history), userRequest = request)

  /** The messages of the person in this turn. A cut keeps the start of the request and the latest correction. */
  private def userRequest(open: Vector[ChatStep], limit: Int): String =
    val text = open.iterator.flatMap(_.messages).filter(_.from == Source.User).map(_.text).mkString("\n\n")
    if text.length <= limit then text
    else
      val note = "\n[… user text omitted …]\n"
      val gap  = if limit >= note.length + 2 then note else textPrefix("…", limit)
      val room = limit - gap.length
      textPrefix(text, room / 2) + gap + textSuffix(text, room - room / 2)

  /** The note of an earlier turn of the window that ran cells: the window shows only its messages and its reply. The
    * note names the reference of each cell with an output, so the model can read it at once, as with the short form of
    * an output (`outputNote`). In the live check of 2026-12-08, a note with no reference gave 3 of 5 right answers.
    */
  private def leftOutCells(turn: ChatTurn): String =
    val refs = turn.steps.flatMap(_.cell).collect { case Cell(_, _, Some(ref)) => s"zoom(\"0.$ref\")" }
    if refs.isEmpty then "[The cells of this turn are left out. search(words) finds a message of this session.]"
    else
      s"[The cells of this turn and their outputs are left out. ${refs.mkString(", ")} reads " +
        s"${if refs.size == 1 then "it" else "them"}, and search(words) finds a message of this session.]"

  /** The note in place of the output of a cell, in the short form of a step message (`chat`). The note gives the number
    * of characters that the short form left out.
    */
  def leftOutNote(chars: Int): String =
    s"[The $chars characters of the output were left out, so that the messages of the turn fit.]"

  /** A message of the history of a chat at the place `order`, oldest first, and its short form, if any. `heard` is true
    * for a step that heard one or more messages.
    */
  private final case class Part(
      order: Int,
      heard: Boolean,
      whole: DynamicValue.Record,
      short: Option[DynamicValue.Record]
  )

  /** The messages of a chat history that fit `room`, oldest first. The newest step comes first. Then each other step
    * that heard a message comes, newest first, in the first of its two forms that fits. A step that fits in neither
    * form stays out, and an older step can come. Then the other steps and the earlier turns come whole, newest first,
    * until one does not fit. A message takes the characters of `measure.messageChars` in `room`.
    */
  private def fitted(
      turns  : Vector[Part],
      steps  : Vector[Part],
      room   : Int,
      measure: TokenMeasure
  ): Vector[(Int, DynamicValue.Record)] =
    val older        = steps.dropRight(1)
    val first        = steps.takeRight(1) ++ older.filter(_.heard).reverse
    val (left, kept) = first.foldLeft((room, Vector.empty[(Int, DynamicValue.Record)])) { case ((free, chosen), part) =>
      (part.whole +: part.short.toVector).find(measure.messageChars(_) <= free) match
        case Some(m) => (free - measure.messageChars(m), chosen :+ (part.order -> m))
        case None    => (free, chosen)
    }
    val rest = newest(turns ++ older.filterNot(_.heard), left)(p => measure.messageChars(p.whole))
    (kept ++ rest.map(p => p.order -> p.whole)).sortBy(_._1)

  /** The projection of the open turn of a chat in `budget`, with no earlier turn: the part of the memory tree (7.1).
    * The view of the memory tree holds the earlier turns. A program call gives its one turn, as `project` does.
    */
  private[harness] def openTurn(journal: Vector[Logged], budget: Int): Projection =
    projection(journal, budget, earlier = false)

  /** A turn of a chat that ended: the messages of the turn, its reply, its steps and its outcome. The window shows it
    * as one message with `heard` and `reply`. The tail of the memory tree shows it as the messages of its steps
    * (`fullTurn`).
    */
  private final case class ChatTurn(
      heard  : Vector[String],
      reply  : String,
      steps  : Vector[ChatStep],
      outcome: TurnOutcome
  )

  /** The full messages of a turn that ended (CODE_HARNESS_DESIGN.md, 7.3, choice 22), with each field cut to `max`
    * characters:
    *
    *   - one message for each step that acted, the same message that the history of the turn had while the turn was
    *     open (`chat`). So the messages of a turn that ended start with the history of each step of that turn.
    *   - a turn that ended with a reply ends with the message of its last step: that step has the reply as its text.
    *   - each other turn gets a closing message. Its observation holds the output of the last cell and the messages of
    *     a last step that did not act. Its text is the report of the outcome (`TurnOutcome.report`), so the model reads
    *     the outcome in words. A reply that is not the text of the last step is the text of a closing message too.
    */
  private def fullTurn(turn: ChatTurn, max: Int, cut: Int): Vector[DynamicValue.Record] =
    val acted = turn.steps.filter(_.acted)
    // The first `cut` outputs that can take the short form take it (CODE_HARNESS_CONTEXT.md, 8.4, step 2).
    val short  = shortened(acted.map(_.cell), cut)
    val before = None +: short
    val steps  = acted.zipWithIndex.map { (step, k) =>
      message(seen(before(k), step.heard, max), step.text, step.code, max)
    }
    val late    = turn.steps.lastOption.filterNot(_.acted).fold(Vector.empty[String])(_.heard)
    val closing = turn.outcome match
      case TurnOutcome.Replied(text) =>
        val replied = late.isEmpty && acted.lastOption.exists(s => s.cell.isEmpty && s.code.isEmpty && s.text == text)
        Option.unless(replied)(text)
      case other => Some(other.report)
    steps ++ closing.map(text => message(seen(short.lastOption.flatten, late, max), text, None, max))

  /** The outputs of a turn that can take the short form: each cell output that is longer than its note. */
  private def cutsOf(cells: Vector[Option[Cell | FailedReply]]): Vector[Int] =
    cells.indices.toVector.filter { i =>
      cells(i) match
        case Some(cell: Cell) => cell.output.length > outputNote(cell.output.length, cell.ref).length
        case _                => false
    }

  /** The cells of a turn with the short form for the first `cut` outputs that can take it (`cutsOf`). */
  private def shortened(cells: Vector[Option[Cell | FailedReply]], cut: Int): Vector[Option[Cell | FailedReply]] =
    cutsOf(cells).take(cut).foldLeft(cells) { (all, i) =>
      all(i) match
        case Some(cell: Cell) => all.updated(i, Some(cell.copy(output = outputNote(cell.output.length, cell.ref))))
        case _                => all
    }

  /** The short form of an output of a turn of the tail (CODE_HARNESS_CONTEXT.md, 8.4, step 2): the number of its
    * characters, and the reference of its message in the memory log, which `zoom` reads.
    */
  def outputNote(chars: Int, ref: Option[Long]): String =
    ref match
      case Some(i) => s"""[The $chars characters of this output were left out. zoom("0.$i") reads them.]"""
      case None    => s"[The $chars characters of this output were left out.]"

  /** True for the journal of a chat. Each `Activated` holds the kind of its session, and the kind never changes. */
  private def isChat(journal: Vector[Logged]): Boolean =
    journal.reverseIterator.map(_.entry).collectFirst { case Entry.Activated(_, config) => config.kind }
      .contains(TurnKind.Chat)

  /** The tokens of the full messages of each turn of a chat that ended (`fullTurn`), oldest first, with each field cut
    * to `tail.field` characters. The measure of `tail` counts the tokens of each message (`TokenMeasure`,
    * CODE_HARNESS_CONTEXT.md, 8.5, layer 2), and the tail of the memory tree counts the turns (`Tail.start`). The text
    * of a turn never changes after its end. Its size changes only when the measure changes: at the end of a turn, with
    * new counts or a new ratio. A program call has no such turn.
    */
  private[harness] def turnSizes(journal: Vector[Logged], tail: TailLimit): Vector[TurnSize] =
    if !isChat(journal) then Vector.empty
    else
      chatTurns(journal)._1.map { turn =>
        val outputs = cutsOf(turn.steps.filter(_.acted).map(_.cell)).size
        TurnSize((0 to outputs).toVector.map { cut =>
          math.ceil(fullTurn(turn, tail.field, cut).iterator.map(tail.measure.tokens).sum).toInt
        })
      }

  /** The full messages of the turns of a chat that ended, from the turn `from`, oldest first (`fullTurn`). The memory
    * tree puts them in the history before the steps of the open turn. A program call has none.
    */
  private[harness] def turnMessages(
      journal: Vector[Logged],
      from   : Int,
      max    : Int,
      cut    : Int = 0
  ): Vector[DynamicValue.Record] =
    if !isChat(journal) then Vector.empty
    else
      val turns  = chatTurns(journal)._1
      val counts = turns.map(turn => cutsOf(turn.steps.filter(_.acted).map(_.cell)).size)
      val before = counts.scanLeft(0)(_ + _)
      turns.indices.drop(from).toVector.flatMap(i => fullTurn(turns(i), max, (cut - before(i)).max(0)))

  /** A step of the open turn of a chat: the messages before it, its text and code, the output of its cell with its
    * time, and the time of its `Acted`. `acted` is true when the step has the outcome of its call: an `Acted`, or an
    * `Unparsed` with the note of the failed reply in place of the cell (9).
    */
  private final case class ChatStep(
      messages: Vector[Entry.Input],
      acted   : Boolean,
      text    : String,
      code    : Option[String],
      cell    : Option[Cell | FailedReply],
      actedAt : Long
  ):
    def heard: Vector[String] = messages.map(quoted)

  private def quoted(input: Entry.Input): String = s"${speaker(input.from)} wrote: ${input.text}"

  /** The turns of a chat that ended, and the steps of the open turn. The reply of a turn that ended with no `Replied`
    * is the text of its report (`TurnOutcome.report`), then the last text of the turn.
    */
  private def chatTurns(journal: Vector[Logged]): (Vector[ChatTurn], Vector[ChatStep]) =
    val refs = MemoryLog.cellRefs(journal)
    final case class Walk(
        turns  : Vector[ChatTurn],
        steps  : Vector[ChatStep],
        pending: Vector[Entry.Input],
        last   : String
    )
    val done = journal.foldLeft(Walk(Vector.empty, Vector.empty, Vector.empty, "")) { (w, logged) =>
      val at = logged.meta.atMillis
      logged.entry match
        case input: Entry.Input   => w.copy(pending = w.pending :+ input)
        case Entry.StepStarted(_) =>
          w.copy(steps = w.steps :+ ChatStep(w.pending, acted = false, "", None, None, at), pending = Vector.empty)
        case Entry.Acted(_, text, code) if w.steps.nonEmpty =>
          val step = w.steps.last.copy(acted = true, text = text, code = code, actedAt = at)
          w.copy(steps = w.steps.dropRight(1) :+ step, last = text)
        case Entry.Unparsed(error, start) if w.steps.nonEmpty =>
          val failed = Some(FailedReply(UnparsedNote.text(error, start)))
          val step   =
            w.steps.last.copy(acted = true, text = UnparsedNote.placeholder(error), cell = failed, actedAt = at)
          w.copy(steps = w.steps.dropRight(1) :+ step)
        case Entry.Observed(output, _, _) if w.steps.nonEmpty =>
          val step = w.steps.last
          val cell = Cell(output, at - step.actedAt, refs.get(logged.seq))
          w.copy(steps = w.steps.dropRight(1) :+ step.copy(cell = Some(cell)))
        case Entry.TurnEnded(outcome) =>
          val reply = outcome match
            case TurnOutcome.Replied(text) => text
            case other                     => Vector(other.report, w.last).filter(_.nonEmpty).mkString(" ")
          // A message after the last step of the turn waits for the next turn, as in the kernel (4.2).
          val turn = ChatTurn(w.steps.flatMap(_.heard), reply, w.steps, outcome)
          Walk(w.turns :+ turn, Vector.empty, w.pending, "")
        case _ => w
    }
    // The messages after the last step belong to the next step, as the first messages of a turn belong to its first step.
    val open =
      if done.pending.isEmpty then done.steps
      else done.steps :+ ChatStep(done.pending, acted = false, "", None, None, 0L)
    (done.turns, open)

  /** Who wrote a message, for the text of the window and of the memory log. */
  private[harness] def speaker(source: Source): String =
    source match
      case Source.User           => "The person"
      case Source.Harness        => "The harness"
      case Source.Controller     => "The controller"
      case Source.Child(session) => s"The session ${session.value}"
      case Source.Parent(_, _)   => "Another session"
      case Source.Policy         => "The model"

  /** The output of a cell, and its time in milliseconds: the time of its `Observed` minus the time of its `Acted`. */
  private final case class Cell(output: String, took: Long, ref: Option[Long] = None)

  /** The output of a step whose reply did not parse: the note of `UnparsedNote.text`, with no time note (9). */
  private final case class FailedReply(note: String)

  /** One step of the open turn: its text and code, the output of its cell with its time when the cell ran, and the time
    * of its `Acted`. `acted` is true when the step has the outcome of its call: an `Acted`, or an `Unparsed` with the
    * note of the failed reply in place of the cell (9).
    */
  private final case class Step(
      acted  : Boolean,
      text   : String,
      code   : Option[String],
      cell   : Option[Cell | FailedReply],
      actedAt: Long
  )

  /** The steps after the last `TurnStarted`. */
  private def openTurn(journal: Vector[Logged]): Vector[Step] =
    val turn = journal.reverse.takeWhile(_.entry != Entry.TurnStarted).reverse
    turn.foldLeft(Vector.empty[Step]) { (steps, logged) =>
      val at = logged.meta.atMillis
      logged.entry match
        case Entry.StepStarted(_)         => steps :+ Step(acted = false, "", None, None, at)
        case Entry.Acted(_, text, code)   => steps.dropRight(1) :+ Step(acted = true, text, code, None, at)
        case Entry.Unparsed(error, start) =>
          val failed = Some(FailedReply(UnparsedNote.text(error, start)))
          steps.dropRight(1) :+ Step(acted = true, UnparsedNote.placeholder(error), None, failed, at)
        case Entry.Observed(output, _, _) if steps.nonEmpty =>
          steps.dropRight(1) :+ steps.last.copy(cell = Some(Cell(output, at - steps.last.actedAt)))
        case _ => steps
    }

  /** The message of a step: the text `observation` that the model saw before the step (`seen`), and the text and the
    * code of the step, each cut to `max` characters. The window keeps no thought, so `reasoning` is empty. The code is
    * the structural value of a `Code["scala"]`, as the record of a `PolicyStep` holds it, so the view of the policy
    * shows it in its fence (docs/signatures/PROMPT_FORMS.md, 7.9, C4). A step with no code has no `code` key. With no
    * such key, the adapter shows the text `None` for the field, and the read of a reply takes `None` as no code.
    */
  private def message(observation: String, text: String, code: Option[String], max: Int): DynamicValue.Record =
    val texts = Vector("observation" -> observation, "reasoning" -> "", "text" -> cut(text, max))
    DynamicValues.record(
      texts.map((key, value) => key -> DynamicValues.string(value)) ++
        code.map(c => "code" -> codeValue(Code["scala"](cut(c, max))))*
    )

  /** The structural value of the code of a step: its wire form, as the record of a `PolicyStep` holds it. */
  private def codeValue(code: Code["scala"]): DynamicValue = Reflects.wireOf(code)(using CodeSchema)

  /** The canonical schema of a code, as the derivation of the policy signature makes it. */
  private val CodeSchema: Schema[Code["scala"]] = Shape.canonicalSchema[Code["scala"]]

  /** The newest messages whose characters (`size`) fit `room`, in their order. The first message that does not fit ends
    * the list, so the oldest messages go first.
    */
  private[harness] def newest[A](messages: Vector[A], room: Int)(size: A => Int): Vector[A] =
    @tailrec
    def take(rest: List[A], left: Int, kept: List[A]): Vector[A] =
      rest match
        case m :: older if size(m) <= left => take(older, left - size(m), m :: kept)
        case _                             => kept.toVector
    take(messages.reverse.toList, room, Nil)
