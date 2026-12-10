package dspy4s.harness

import dspy4s.core.contracts.{DspyError, History, RuntimeContext}
import dspy4s.harness.guest.StrategyName
import dspy4s.harness.kernel.{DerivationName, Logged}
import dspy4s.programs.strategies.Predict
import dspy4s.signatures.Signature
import zio.blocks.schema.{DynamicValue, Schema}

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import scala.annotation.tailrec
import scala.collection.concurrent.TrieMap

/** The input of the leaf `summarize` of the prefix summary (CODE_HARNESS_CONTEXT.md, 8.1, rule 4): the summary of the
  * turns that left the history before, and the messages of the turns that leave it now, oldest first. Each message
  * starts with its reference, for example `[0.12]`.
  */
final case class PrefixInput(previous: String, turns: String) derives Schema

/** The output of `summarize`: the new summary of all the turns that left the history. */
final case class PrefixText(summary: String) derives Schema

/** The result of one `summarize` call for its inputs (`PrefixSummary.key`). */
enum Summarized derives CanEqual:

  /** The new summary. */
  case Made(summary: String)

  /** A reply that rule 5 refuses: empty, longer than the limit, not shorter than its source, or cut at the token limit
    * of the provider. The same inputs give the same refusal, so a later update makes no new call for them.
    */
  case Refused

/** The failed `summarize` calls of one activation, by the key of their inputs (`PrefixSummary.key`; the review of
  * 2026-12-09, finding 9). After `PrefixSummary.MaxFailedCalls` failed calls for a key, its move leaves with no
  * summary, as after a refusal. A stop of a call and a spent budget are no failure.
  *
  * Only the strategy that makes the calls adds a failure. The strategy of the turns of the same activation reads the
  * counts, so the turn and the builder both see a key past its limit. The counts are in memory only, and the session
  * file keeps no failure (the choice of 2026-12-09). So a reopen tries each key again: the person can fix the model or
  * its options before it. One activation makes at most `MaxFailedCalls` failed calls for each key.
  */
final class FailedCalls:
  private val counts = ConcurrentHashMap[String, Int]()

  /** The failed calls for `key` in this activation. */
  def failuresOf(key: String): Int = counts.getOrDefault(key, 0)

  /** Adds one failed call for `key`, and gives the new count. */
  def addFailure(key: String): Int = counts.merge(key, 1, (a, b) => a + b)

/** Who makes the `summarize` calls of a prefix summary (the review of 2026-12-09, findings 9 and 10). */
enum SummaryCalls:

  /** The update makes its own calls through `runner`, and spends each one from `budget`. A spent budget makes the turns
    * wait for the next budget. `failures` counts the failed calls of the activation. A builder has this source.
    */
  case Own(runner: PolicyRunner, budget: () => Budget, failures: FailedCalls)

  /** The update makes no call. It reads the results of the store, and `failures`, the failed calls of the builder of
    * the same activation. A move with no result waits for the builder. The turns of a work session have this source, so
    * a turn never waits for a summary (the choice of 2026-12-08).
    */
  case ReadOnly(failures: FailedCalls)

  /** No summary call at all: summaryCalls 0, the CLI flag `--no-memory-calls`. A move with no result in the store
    * leaves with no summary at once, and the update writes nothing to the store.
    */
  case Off

/** A place of the chain of the prefix summary: `covered` turns left the history, and `before` is the digest of their
  * summary (`PrefixSummary.digest`). The store keeps the move of the chain after each place (`SummaryStore.link`). Only
  * `of` makes a place, so `before` is always the digest of a summary.
  */
final case class ChainPlace private (covered: Int, before: String) derives CanEqual

object ChainPlace:

  /** The place after `covered` turns with the summary `summary`. */
  def of(covered: Int, summary: String): ChainPlace = ChainPlace(covered, PrefixSummary.digest(summary))

/** The results of the `summarize` calls of the prefix summary, by the digest of their inputs, and the chain of the
  * moves that have a result (the review of 2026-12-09, finding 3). A result never changes for a key, and a move never
  * changes for a place. A work session keeps them in its session file, so a reopen makes no call again. A program call
  * and the tests keep them in memory.
  */
trait SummaryStore:
  def get(key: String): Option[Summarized]
  def put(key: String, result: Summarized): Unit

  /** The move after `place`: the number of the turns that left the history after it, or none when the store has no link
    * from `place`. One read of the store.
    */
  def moveAfter(place: ChainPlace): Option[Int]

  /** Keeps the move `first` after `place`. A place that has a move keeps it. */
  def link(place: ChainPlace, first: Int): Unit

object SummaryStore:

  /** A store in memory. */
  def fresh(): SummaryStore =
    new SummaryStore:
      private val results                                       = ConcurrentHashMap[String, Summarized]()
      private val links                                         = TrieMap.empty[ChainPlace, Int]
      def get(key        : String): Option[Summarized]          = Option(results.get(key))
      def put(key        : String, result   : Summarized): Unit = results.putIfAbsent(key, result): Unit
      def moveAfter(place: ChainPlace): Option[Int]             = links.get(place)
      def link(place     : ChainPlace, first: Int): Unit        = links.putIfAbsent(place, first): Unit

/** The derived data of the prefix summary: the memory log (`MemoryLog.messages`) for `zoom`, the number of the turns
  * that left the history (`covered`), the summary of those turns, the ranges of the log of the turns that left with no
  * summary (rule 5), the range of the turns that left and whose summary is not ready (`pending`), and the limit of the
  * tail of the update (`limit`). Each step of a turn projects with this limit (the review of 2026-12-09, finding 15).
  */
final case class PrefixState(
    log    : Vector[MemoryMessage],
    covered: Int,
    summary: String,
    dropped: Vector[(Long, Long)],
    pending: Option[(Long, Long)],
    limit  : TailLimit
) derives CanEqual

/** The prefix summary (CODE_HARNESS_CONTEXT.md, 8.1 and 8.4, step 3): the strategy of a work session that keeps the
  * newest turns in full and one summary of the older turns.
  *
  *   - The tail is the tail of the memory tree with the cuts of step 2 (`Tail.fold`): the newest turns that ended, in
  *     full, with the old outputs in their short form when the tail passed its limit.
  *   - Each move of the start of the tail gets one `summarize` call (`Tail.starts`), as the turns ended one after the
  *     other, also when an update reads many turns. The call reads the summary before and the messages of the turns
  *     that leave, each with its reference, and writes one new summary. So the summary gets the goal and the
  *     corrections of the person from the summary before.
  *   - The chain of the moves never goes back (the review of 2026-12-09, finding 3). The store links each move that has
  *     a result to its place (`ChainPlace`). An update follows the stored links first, and then adds the moves of the
  *     limit of now after the last stored move (`walk`). So after a change of the limit (a new estimate of the tokens,
  *     a model with another window, an overflow, a reopen), each stored summary stays in use. A builder and an update
  *     walk the same links, so they find the same calls in the store.
  *   - The harness uses the new summary only when it has at most `summaryChars` characters, and it is shorter than its
  *     source (rule 5). The harness also refuses a reply that the provider cut at its token limit
  *     (`MarkerAdapter.CutMessage`). After a refusal, the summary stays as it was, and the field memory names the
  *     references of the turns that left with no summary. The store keeps the refusal, so no later call asks again.
  *   - `calls` (`SummaryCalls`) tells who makes the calls. Each move has one outcome (`PrefixSummary.Outcome`, the
  *     review of 2026-12-09, findings 9 and 10). A failed call, a stopped call and a spent budget keep no result. Then
  *     the summary of the moves before stays, the field memory names the turns whose summary is not ready, and a later
  *     update calls again. Only a failed call counts (`FailedCalls`). After `MaxFailedCalls` failed calls for one key
  *     in one activation, the move leaves with no summary, as after a refusal. So a failure that comes again for the
  *     same input makes no calls with no end.
  *   - With `SummaryCalls.ReadOnly`, an update makes no call: it reads the results of the store. A work session has a
  *     background builder (`PrefixBuilder`) that makes the calls, so a turn never waits for a summary (the choice of
  *     2026-12-08). Until the builder stores a result, the field memory names the turns whose summary is not ready.
  *   - With `SummaryCalls.Off` (`--no-memory-calls`), no summary is on its way, so each move with no stored result
  *     leaves with no summary at once.
  *   - The field memory fits in `PrefixSummary.room(summaryChars)` (finding 11). Adjacent ranges with no summary give
  *     one note. The notes take at most `NotesChars`, with a count of the ranges that they leave out.
  *   - `project` puts the summary in the field memory, the full messages of the turns that did not leave in the history
  *     (`Window.turnMessages`), and then the steps of the open turn. The prompt changes before the open turn only when
  *     the tail passes its limit, so the prompt cache holds between two changes. The cut outputs come from the limit of
  *     the update (`PrefixState.limit`), so each step of a turn has the same history before the open turn, also after a
  *     `ModelChanged` during the turn (finding 15).
  *   - `zoom("0.i")` reads the message `i` of the memory log, as in the memory tree.
  *   - The store keeps each summary by the digest of its source, so a second update of the same journal makes no call.
  */
final class PrefixSummary(
    summarize   : Predict[PrefixInput, PrefixText],
    store       : SummaryStore,
    calls       : SummaryCalls,
    tail        : () => TailLimit,
    summaryChars: Int,
    options     : () => DynamicValue.Record = () => DynamicValue.Record.empty,
    progress    : MemoryProgress            = MemoryProgress.none
) extends ContextStrategy:
  import PrefixSummary.Outcome
  type D = PrefixState

  val name: StrategyName = StrategyName.PrefixSummary

  def empty: PrefixState = PrefixState(Vector.empty, 0, "", Vector.empty, None, TailLimit.none)

  /** The state of `journal`: the log, and the walk of the chain of the moves of the tail from the first turn (`walk`),
    * with the limit of the tail of now. The walk reads the store, so it is cheap when the results are there.
    */
  def update(journal: Vector[Logged], d: PrefixState)(using RuntimeContext): Either[DspyError, PrefixState] =
    val log   = d.log ++ MemoryLog.messages(journal).drop(d.log.size)
    val limit = tail()
    val sizes = Window.turnSizes(journal, limit.field)
    val moves = Tail.starts(sizes, limit).map(_.first).distinct.filter(_ > 0)
    Right(walk(PrefixSummary.Walk(log, sizes.size, moves, limit), 0, "", Vector.empty))

  /** The state after the walk from `covered` turns with `summary` (the review of 2026-12-09, finding 3).
    *
    *   - The next move is the move that the store links to this place, else the first move of the limit of the update
    *     after `covered`. So the walk follows each stored move first, and then adds the moves of the limit of now after
    *     the last stored move. A smaller limit adds moves after the stored chain.
    *   - A larger limit does not undo a stored move: the walk follows each stored link, so `covered` never goes down.
    *     The turns of a stored move are in its summary. A move back would show them two times, in the summary and in
    *     the history, or it would need new calls for a chain of fewer turns.
    *   - Only a strategy with `SummaryCalls.Own` writes a link: for each move that has a result, after its result, so a
    *     reader that finds a link finds the result. A move with no result gets no link, also a move past the limit of
    *     its failed calls. So a reopen tries it again.
    *   - A move with no summary leaves with a note, and the walk goes on. It has a refusal, a key past the limit of its
    *     failed calls, or no calls at all. Each other move with no result ends the walk: the turns from it to the last
    *     move are pending.
    *
    * A stored link counts only when it goes forward and stays within the turns that ended, and so does each move of the
    * limit. So `covered` goes up at each move, and the walk ends after at most `at.ended` moves.
    */
  @tailrec
  private def walk(
      at     : PrefixSummary.Walk,
      covered: Int,
      summary: String,
      dropped: Vector[(Long, Long)]
  )(using RuntimeContext): PrefixState =
    val place  = ChainPlace.of(covered, summary)
    val linked = store.moveAfter(place).filter(first => first > covered && first <= at.ended)
    linked.orElse(at.moves.find(_ > covered)) match
      case None        => PrefixState(at.log, covered, summary, dropped, None, at.limit)
      case Some(first) =>
        val (from, until) = PrefixSummary.span(at.log, covered, first)
        outcomeOf(summary, PrefixSummary.source(at.log, from, until)) match
          case Outcome.PastLimit | Outcome.Off       => walk(at, first, summary, dropped :+ (from -> until))
          case Outcome.Stored(Summarized.Made(text)) =>
            linkMove(place, linked, first)
            walk(at, first, text, dropped)
          case Outcome.Stored(Summarized.Refused) =>
            linkMove(place, linked, first)
            walk(at, first, summary, dropped :+ (from -> until))
          case Outcome.NotBuilt | Outcome.Spent | Outcome.Failed | Outcome.Stopped =>
            val last    = at.moves.lastOption.fold(first)(_.max(first))
            val pending = Some(from -> PrefixSummary.span(at.log, covered, last)._2)
            PrefixState(at.log, last, summary, dropped, pending, at.limit)

  /** Links the move `first` to `place` when this strategy makes its own calls and the store has no link from `place`.
    */
  private def linkMove(place: ChainPlace, linked: Option[Int], first: Int): Unit =
    calls match
      case SummaryCalls.Own(_, _, _)                   => if linked.isEmpty then store.link(place, first)
      case SummaryCalls.ReadOnly(_) | SummaryCalls.Off => ()

  /** The outcome of the move with the summary `previous` and the messages `source` (rule 5): the result of the store
    * first, then the source of the calls decides. A key past the limit of its failed calls makes no call.
    */
  private def outcomeOf(previous: String, source: String)(using RuntimeContext): Outcome =
    val key = PrefixSummary.key(previous, source)
    store.get(key) match
      case Some(result) => Outcome.Stored(result)
      case None         => calls match
          case SummaryCalls.Off                => Outcome.Off
          case SummaryCalls.ReadOnly(failures) =>
            if failures.failuresOf(key) >= PrefixSummary.MaxFailedCalls then Outcome.PastLimit else Outcome.NotBuilt
          case SummaryCalls.Own(runner, budget, failures) =>
            if failures.failuresOf(key) >= PrefixSummary.MaxFailedCalls then Outcome.PastLimit
            else if budget().spend().isLeft then Outcome.Spent
            else called(runner, failures, key, previous, source)

  /** The outcome of one `summarize` call for `key`. The store keeps a summary and a refusal. A failed call adds one to
    * the failures of `key`, and a stop adds nothing.
    */
  private def called(runner: PolicyRunner, failures: FailedCalls, key: String, previous: String, source: String)(using
      RuntimeContext
  ): Outcome =
    progress.summaries(0, 1)
    // The call gives the error of the model in its value, so an error of the runner is a stop (`PolicyRunner.run`).
    val reply =
      val leaf = MarkerAdapter.leafContext(summon[RuntimeContext])
      try runner.run(() => Right(summarize(PrefixInput(previous, source), options())(using leaf)))
      finally
        progress.summaries(1, 1)
        progress.summariesEnded()
    def stored(result: Summarized): Outcome =
      store.put(key, result)
      Outcome.Stored(result)
    reply match
      case Left(_)                  => Outcome.Stopped
      case Right(Right(prediction)) =>
        val text = prediction.output.summary.trim
        stored(
          if text.nonEmpty && text.length <= summaryChars && text.length < previous.length + source.length then
            Summarized.Made(text)
          else Summarized.Refused
        )
      case Right(Left(error)) if error.message.contains(MarkerAdapter.CutMessage) => stored(Summarized.Refused)
      case Right(Left(_))                                                         =>
        if failures.addFailure(key) >= PrefixSummary.MaxFailedCalls then Outcome.PastLimit else Outcome.Failed

  /** The view of `journal` with the limit of the tail of the update of `d` (finding 15): a `ModelChanged` during a turn
    * changes the tail of the next update, and not the steps of this turn.
    */
  def project(journal: Vector[Logged], d: PrefixState, budget: Int): Projection =
    val open  = Window.openTurn(journal, budget)
    val cut   = if d.limit.chars > 0 then Tail.fold(Window.turnSizes(journal, d.limit.field), d.limit).cut else 0
    val ended = Window.turnMessages(journal, d.covered, Window.fieldChars(budget), cut)
    open.copy(
      history = if ended.isEmpty then open.history else History(ended ++ open.history.messages),
      memory = PrefixSummary.memory(d)
    )

  /** The budget of the open turn, the room of the summary and of its notes, and the limit of the tail. */
  override def maxSize(budget: Int): Int = budget + summaryChars + PrefixSummary.NotesChars + tail().chars

  override def zoom(d: PrefixState, ref: String): Either[String, String] =
    ref match
      case PrefixSummary.Message(i) if i.toLongOption.exists(n => n >= 0 && n < d.log.size) =>
        Right(d.log(i.toInt).text)
      case _ => Left(
          s"$ref is not a message of this session. A reference is 0.i, for example 0.${(d.log.size - 1).max(0)}, " +
            s"and this session has the messages 0.0 to 0.${(d.log.size - 1).max(0)}."
        )

object PrefixSummary:

  /** The default most characters of the summary. */
  val DefaultSummaryChars = 12_000

  /** The most characters of the source of one `summarize` call. A longer source keeps its end, the newest messages. */
  val MaxSource = 60_000

  /** The room of the notes of the field memory, each with its newline (`notes`). It holds the notes of the turns that
    * left with no summary, the line of the ranges that these notes leave out, and the note of the pending turns. The
    * last two lines have at most about 140 characters each, also with 19-digit references, so the room always holds
    * them.
    */
  val NotesChars = 2_000

  /** The most failed `summarize` calls for one key in one activation (`FailedCalls`; the review of 2026-12-09, finding
    * 9). After them, the move of the key leaves with no summary, and the activation makes no call for it.
    */
  val MaxFailedCalls = 3

  /** The characters of the field memory with a summary of at most `summaryChars` characters: the header, its newline,
    * the summary and the notes. The tail of a work session takes the characters that stay after this room
    * (`HarnessLimits.tail`).
    */
  def room(summaryChars: Int): Int = Header.length + 1 + summaryChars + NotesChars

  private val Message = """0\.(\d+)""".r

  /** The instructions of `summarize`. */
  val instructions: String =
    "Write the new summary of the earlier part of a work session. `previous` is the summary of the oldest turns, and " +
      "`turns` holds the messages of the turns that leave the conversation now, oldest first. Keep the goal of the " +
      "person, each correction and decision of the person, the state of the work and the open work, and each name, " +
      "path, number and error that a later step can need. For a detail that you leave out, write its reference, for " +
      "example zoom(\"0.12\"), so a later step can read it. Write at most 8,000 characters."

  /** The header of the field memory. */
  val Header: String = "The summary of the older turns of this session. zoom(\"0.i\") reads the message 0.i in full."

  /** A prefix summary with the leaf `summarize` and these instructions, and the calls `calls`. */
  def withLeaf(
      store       : SummaryStore,
      tail        : () => TailLimit,
      calls       : SummaryCalls,
      summaryChars: Int                       = DefaultSummaryChars,
      options     : () => DynamicValue.Record = () => DynamicValue.Record.empty,
      progress    : MemoryProgress            = MemoryProgress.none
  ): PrefixSummary =
    val signature = Signature.derived[PrefixInput, PrefixText]("summarize", instructions)
    PrefixSummary(Predict(signature, name = Some("summarize")), store, calls, tail, summaryChars, options, progress)

  /** The outcome of one move of the chain (the review of 2026-12-09, findings 9 and 10). The walk goes on after
    * `Stored`, `PastLimit` and `Off`. Each other case ends the walk: the turns of the move wait for a summary, and a
    * later update tries again.
    */
  private[harness] enum Outcome derives CanEqual:

    /** The store has the result of the move: from before, or from a new call. */
    case Stored(result: Summarized)

    /** The calls for the key failed `MaxFailedCalls` times in this activation. The move leaves with no summary, as
      * after a refusal, and the store keeps nothing, so the next activation tries again.
      */
    case PastLimit

    /** The strategy makes no call (`SummaryCalls.Off`): the move leaves with no summary. */
    case Off

    /** The strategy only reads (`SummaryCalls.ReadOnly`), and the builder did not store a result yet. */
    case NotBuilt

    /** The summary calls of the turn are spent. The next turn has a new budget. */
    case Spent

    /** The call failed, and the key is below the limit of its failed calls. */
    case Failed

    /** A stop cut the call: a stop of the turn, or the close of the builder. A stop is no failure. */
    case Stopped

  /** The range `[from, until)` of the log of the turns from `covered` to the turn before `first`: the messages after
    * the reply of the turn `covered - 1`, up to and with the reply of the turn `first - 1`.
    */
  private[harness] def span(log: Vector[MemoryMessage], covered: Int, first: Int): (Long, Long) =
    val replies = log.indices.filter(log(_).kind == MessageKind.Reply).map(_ + 1L)
    val from    = if covered == 0 then 0L else replies.lift(covered - 1).getOrElse(log.size.toLong)
    val until   = replies.lift(first - 1).getOrElse(log.size.toLong)
    (from, until)

  /** The messages `[from, until)` of the log, each with its reference, oldest first, cut to their last `MaxSource`
    * characters.
    */
  private[harness] def source(log: Vector[MemoryMessage], from: Long, until: Long): String =
    val text = (from until until).map(i => s"[0.$i] ${log(i.toInt).text}").mkString("\n\n")
    textSuffix(text, MaxSource)

  /** The fixed inputs of one walk of the chain: the log, the number of the turns that ended, the moves of the start of
    * the tail with the limit of the update (`Tail.starts`), oldest first, and that limit.
    */
  private final case class Walk(log: Vector[MemoryMessage], ended: Int, moves: Vector[Int], limit: TailLimit)

  /** The digest of a summary call: its two inputs. */
  private[harness] def key(previous: String, source: String): String =
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(previous.getBytes(UTF_8))
    digest.update(0.toByte)
    digest.update(source.getBytes(UTF_8))
    digest.digest().map(b => f"$b%02x").mkString

  /** The digest of a summary, for the place of a move of the chain (`ChainPlace`). */
  private[harness] def digest(summary: String): String =
    MessageDigest.getInstance("SHA-256").digest(summary.getBytes(UTF_8)).map(b => f"$b%02x").mkString

  /** The field memory of `d`: the header, the summary, the notes of the turns with no summary, and the note of the
    * pending turns. Empty while no turn left the history. The notes and their newlines take at most `NotesChars`
    * (`notes`), so the field memory fits in `room` (the review of 2026-12-09, finding 11).
    */
  private[harness] def memory(d: PrefixState): String =
    val waits = d.pending.map((from, until) =>
      s"The messages 0.$from to 0.${until - 1} left, and their summary is not ready. zoom(\"0.i\") reads one of them."
    )
    val notes = PrefixSummary.notes(merged(d.dropped), NotesChars - waits.fold(0)(_.length + 1))
    val parts = Option.when(d.summary.nonEmpty)(d.summary).toVector ++ notes ++ waits
    if parts.isEmpty then "" else (Header +: parts).mkString("\n")

  /** `dropped` with each two adjacent ranges as one range, so a run of moves with no summary gives one note (finding
    * 11). The state keeps one range for each move.
    */
  private[harness] def merged(dropped: Vector[(Long, Long)]): Vector[(Long, Long)] =
    dropped.foldLeft(Vector.empty[(Long, Long)]) { (done, range) =>
      done.lastOption match
        case Some((from, until)) if until == range._1 => done.init :+ (from -> range._2)
        case _                                        => done :+ range
    }

  /** The notes of `ranges`, oldest first, in at most `room` characters with a newline for each note (finding 11). They
    * are the oldest notes that fit, then one line with the count and the messages of the other ranges. With no range,
    * no note.
    */
  private[harness] def notes(ranges: Vector[(Long, Long)], room: Int): Vector[String] =
    val each = ranges.map((from, until) =>
      s"The messages 0.$from to 0.${until - 1} left with no summary. zoom(\"0.i\") reads one of them."
    )
    def lines(shown: Int): Vector[String] = each.take(shown) ++ more(ranges.drop(shown))
    (each.size to 0 by -1).find(shown => lines(shown).map(_.length + 1).sum <= room).fold(lines(0))(lines)

  /** The line of the ranges `left` that the notes leave out: their count, and the messages from the first one to the
    * last one. None for no range.
    */
  private def more(left: Vector[(Long, Long)]): Option[String] =
    left match
      case (from, until) +: rest =>
        val end = rest.lastOption.fold(until)(_._2)
        Some(
          s"${left.size} more ranges of messages from 0.$from to 0.${end - 1} left with no summary. " +
            "zoom(\"0.i\") reads one of them."
        )
      case _ => None

/** The prefix summary as a derivation of a builder (the choice of 2026-12-08): `summary` has `SummaryCalls.Own`, makes
  * the `summarize` calls, and puts each result and its link in the store. The turns of the session read the store with
  * a strategy with `SummaryCalls.ReadOnly` and the same `FailedCalls`. So a turn never waits for a summary, and it sees
  * each key past the limit of its failed calls. The builder walks the whole chain at each build: the stored links, then
  * the moves of the limit of now. The store makes each call once, and a failed call at most `MaxFailedCalls` times in
  * one activation (the review of 2026-12-09, finding 9).
  */
final class PrefixBuilder(summary: PrefixSummary) extends BuiltDerivation:

  val name: DerivationName = DerivationName.Summary

  /** The prefix summary records no `DerivedRead`, so it has no build number. */
  def newest: Long = 0L

  def build(journal: Vector[Logged])(using RuntimeContext): Unit = summary.update(journal, summary.empty): Unit
