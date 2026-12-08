package dspy4s.harness

import dspy4s.core.contracts.{DspyError, History, RuntimeContext}
import dspy4s.harness.guest.StrategyName
import dspy4s.harness.kernel.Logged
import dspy4s.programs.strategies.Predict
import dspy4s.signatures.Signature
import zio.blocks.schema.{DynamicValue, Schema}

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** The input of the leaf `summarize` of the prefix summary (CODE_HARNESS_CONTEXT.md, 8.1, rule 4): the summary of the
  * turns that left the history before, and the messages of the turns that leave it now, oldest first. Each message
  * starts with its reference, for example `[0.12]`.
  */
final case class PrefixInput(previous: String, turns: String) derives Schema

/** The output of `summarize`: the new summary of all the turns that left the history. */
final case class PrefixText(summary: String) derives Schema

/** The summaries of the prefix summary, by the digest of their source. A summary never changes for a key. A program
  * call and the tests keep them in memory.
  */
trait SummaryStore:
  def get(key: String): Option[String]
  def put(key: String, summary: String): Unit

object SummaryStore:

  /** A store in memory. */
  def inMemory(): SummaryStore =
    new SummaryStore:
      private val texts                           = ConcurrentHashMap[String, String]()
      def get(key: String): Option[String]        = Option(texts.get(key))
      def put(key: String, summary: String): Unit = texts.putIfAbsent(key, summary): Unit

/** The derived data of the prefix summary: the memory log (`MemoryLog.messages`) for `zoom`, the number of the turns
  * that left the history (`covered`), the summary of those turns, and the ranges of the log of the turns that left with
  * no summary.
  */
final case class PrefixState(
    log    : Vector[MemoryMessage],
    covered: Int,
    summary: String,
    dropped: Vector[(Long, Long)]
) derives CanEqual

/** The prefix summary (CODE_HARNESS_CONTEXT.md, 8.1 and 8.4, step 3): the strategy of a work session that keeps the
  * newest turns in full and one summary of the older turns.
  *
  *   - The tail is the tail of the memory tree with the cuts of step 2 (`Tail.fold`): the newest turns that ended, in
  *     full, with the old outputs in their short form when the tail passed its limit.
  *   - When turns leave the tail, `update` makes one `summarize` call. The call reads the summary before and the
  *     messages of the turns that leave, each with its reference, and writes one new summary. So the summary gets the
  *     goal and the corrections of the person from the summary before.
  *   - The harness uses the new summary only when it has at most `summaryChars` characters, and it is shorter than its
  *     source (rule 5). The harness also refuses a reply that the provider cut at its token limit
  *     (`MarkerAdapter.whole`). After a refusal, a failed or a stopped call, or a spent budget, the summary stays as it
  *     was, and the field memory names the references of the turns that left with no summary.
  *   - `project` puts the summary in the field memory, the full messages of the turns that did not leave in the history
  *     (`Window.turnMessages`), and then the steps of the open turn. The prompt changes before the open turn only when
  *     the tail passes its limit, so the prompt cache holds between two changes.
  *   - `zoom("0.i")` reads the message `i` of the memory log, as in the memory tree.
  *   - The store keeps each summary by the digest of its source, so a second update of the same journal makes no call.
  */
final class PrefixSummary(
    summarize   : Predict[PrefixInput, PrefixText],
    store       : SummaryStore,
    leafRunner  : PolicyRunner,
    summaries   : () => Budget,
    tail        : () => TailLimit,
    summaryChars: Int,
    options     : () => DynamicValue.Record = () => DynamicValue.Record.empty,
    progress    : MemoryProgress            = MemoryProgress.none
) extends ContextStrategy:
  type D = PrefixState

  val name: StrategyName = StrategyName.PrefixSummary

  def empty: PrefixState = PrefixState(Vector.empty, 0, "", Vector.empty)

  def update(journal: Vector[Logged], d: PrefixState)(using RuntimeContext): Either[DspyError, PrefixState] =
    val log   = d.log ++ MemoryLog.messages(journal).drop(d.log.size)
    val limit = tail()
    val first = Tail.fold(Window.turnSizes(journal, limit.field), limit).first
    if first <= d.covered then Right(d.copy(log = log))
    else
      val (from, until) = PrefixSummary.span(log, d.covered, first)
      val source        = PrefixSummary.source(log, from, until)
      val summary       = summaryOf(d.summary, source)
      val next          = summary match
        case Some(text) => d.copy(summary = text)
        case None       => d.copy(dropped = d.dropped :+ (from -> until))
      Right(next.copy(log = log, covered = first))

  /** The new summary for the summary `previous` and the messages `source`, or none after a refusal, a failed or a
    * stopped call, or a spent budget (rule 5). The store comes first.
    */
  private def summaryOf(previous: String, source: String)(using RuntimeContext): Option[String] =
    val key = PrefixSummary.key(previous, source)
    store.get(key).orElse {
      if summaries().spend().isLeft then None
      else
        progress.summaries(0, 1)
        val reply =
          val leaf = MarkerAdapter.leafContext(summon[RuntimeContext], whole = true)
          try
            leafRunner.run(() =>
              summarize(PrefixInput(previous, source), options())(using leaf).left.map(_.message)
            )
          finally
            progress.summaries(1, 1)
            progress.summariesEnded()
        reply.toOption.map(_.output.summary.trim).filter(text =>
          text.nonEmpty && text.length <= summaryChars && text.length < previous.length + source.length
        ).map { text =>
          store.put(key, text)
          text
        }
    }

  def project(journal: Vector[Logged], d: PrefixState, budget: Int): Projection =
    val open  = Window.openTurn(journal, budget)
    val limit = tail()
    val cut   = if limit.chars > 0 then Tail.fold(Window.turnSizes(journal, limit.field), limit).cut else 0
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

  /** The room of the notes of the turns that left with no summary. */
  val NotesChars = 2_000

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

  /** A prefix summary with the leaf `summarize` and these instructions. */
  def withLeaf(
      store       : SummaryStore,
      tail        : () => TailLimit,
      leafRunner  : PolicyRunner              = PolicyRunner.Direct,
      summaries   : () => Budget              = () => Budget(Int.MaxValue),
      summaryChars: Int                       = DefaultSummaryChars,
      options     : () => DynamicValue.Record = () => DynamicValue.Record.empty,
      progress    : MemoryProgress            = MemoryProgress.none
  ): PrefixSummary =
    val signature = Signature.derived[PrefixInput, PrefixText]("summarize", instructions)
    PrefixSummary(
      Predict(signature, name = Some("summarize")),
      store,
      leafRunner,
      summaries,
      tail,
      summaryChars,
      options,
      progress
    )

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

  /** The digest of a summary call: its two inputs. */
  private[harness] def key(previous: String, source: String): String =
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(previous.getBytes(UTF_8))
    digest.update(0.toByte)
    digest.update(source.getBytes(UTF_8))
    digest.digest().map(b => f"$b%02x").mkString

  /** The field memory of `d`: the header and the summary, and a note for the turns that left with no summary. Empty
    * while no turn left the history.
    */
  private[harness] def memory(d: PrefixState): String =
    val notes = d.dropped.map((from, until) =>
      s"The messages 0.$from to 0.${until - 1} left with no summary. zoom(\"0.i\") reads one of them."
    )
    val parts = (Option.when(d.summary.nonEmpty)(d.summary).toVector ++ notes)
    if parts.isEmpty then "" else (Header +: parts).mkString("\n")
