package dspy4s.harness

import dspy4s.core.contracts.{DspyError, History, RuntimeContext}
import dspy4s.harness.guest.StrategyName
import dspy4s.harness.kernel.{DerivationName, Logged}
import dspy4s.programs.strategies.Predict
import dspy4s.signatures.Signature
import zio.blocks.schema.{DynamicValue, Schema}

import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import scala.annotation.tailrec

/** The input of the leaf `compress` (CODE_HARNESS.md, 6.1): one message, longer than a line. The strategy cuts it to
  * `MemoryTree.MaxSource` characters first, so a very long message does not fill the context of the model.
  */
final case class CompressInput(message: String) derives Schema

/** The input of the leaf `merge` (6.1): the lines of two adjacent nodes, oldest first. */
final case class MergeInput(older: String, newer: String) derives Schema

/** The input of the leaf `shorten` (CODE_HARNESS_DESIGN.md, 7.2, choice 8): a reply of `compress` or `merge` with more
  * than `MemoryLine.MaxBytes` bytes. `shorten` writes the same content in a shorter line, so the cut of `MemoryLine.of`
  * does not remove the end of the line, where the newest messages are. The field is not `line`, because a signature
  * needs a different name for each field, and `line` is the field of the output.
  */
final case class ShortenInput(summary: String) derives Schema

/** The output of `compress`, `merge` and `shorten` (6.1): one summary line. A reply of `compress` or `merge` with more
  * than 512 bytes gets one `shorten` call (7.2, choice 8). `MemoryLine.of` cuts each line to 512 bytes.
  */
final case class Summary(line: String) derives Schema

/** The built lines of one session (CODE_HARNESS_DESIGN.md, 7 and 7.1): derived data with a journal of its own. The host
  * keeps them in the session file, so a reopen makes no new LM call. A program call keeps them in memory.
  *
  * A key holds the digest of the texts under the node, so a line of other messages is never used. A line never changes
  * (the law Immutability): `putAll` keeps the line of a key that has one.
  *
  * Each line has the build number of the write that added it (7.2, choice 3). The numbers of a store only go up, so a
  * read up to a number gives the same lines after later writes, and a turn records the number that it read
  * (`Entry.DerivedRead`).
  */
trait LineStore:

  /** The line of `key`, when a write with the build number `upTo` or an earlier one added it. */
  def get(key: LineKey, upTo: Long): Option[MemoryLine]

  /** The newest build number: the number of the last write that added a line, or 0 when no write added one. */
  def newest: Long

  /** Adds the lines of one update, in one transaction when the store has a file. The new lines get the next build
    * number. A key that has a line keeps it, so a write with no new line adds no number. It gives `newest` after the
    * write.
    */
  def putAll(lines: Vector[(LineKey, MemoryLine)]): Long

object LineStore:

  /** A store in memory, for a program call and for the laws. */
  def inMemory(): LineStore =
    new LineStore:
      private val lines = ConcurrentHashMap[LineKey, (MemoryLine, Long)]()
      private val last  = AtomicLong(0L)

      def get(key: LineKey, upTo: Long): Option[MemoryLine] =
        Option(lines.get(key)).collect { case (line, build) if build <= upTo => line }

      def newest: Long = last.get

      def putAll(added: Vector[(LineKey, MemoryLine)]): Long =
        synchronized {
          val fresh = last.get + 1
          val kept  = added.count((key, line) => Option(lines.putIfAbsent(key, (line, fresh))).isEmpty)
          if kept > 0 then last.set(fresh)
          last.get
        }

object ZoomSource:

  /** The message `0.i` of `log`, for a strategy with no memory. */
  private[harness] def message(log: Vector[MemoryMessage], ref: String): Either[String, String] =
    ref match
      case s"0.$i" if i.toIntOption.exists(n => n >= 0 && n < log.size) => Right(log(i.toInt).text)
      case _ if log.isEmpty                                             => Left(ContextStrategy.NoMemory)
      case _                                                            => Left(s"$ref is not a message of this session. The messages are 0.0 to 0.${log.size - 1}.")

/** The derived data of the memory tree (7.1): the memory, and the view of the messages before the open turn. */
final case class MemoryState(memory: Memory, view: View) derives CanEqual

/** What `zoom` of a cell reads (7.1): the derived data of the strategy after the last policy call. The effects set a
  * new reader after each update of the worker, and a cell runs only after that update, so a volatile reader is enough.
  * With no reader, `zoom` gives the error of a session with no memory tree.
  */
final class ZoomSource:
  @volatile private var reader: String => Either[String, String] = _ => Left(ContextStrategy.NoMemory)

  /** The text of the part `ref` of the memory, or an error with a plain message. */
  def zoom(ref: String): Either[String, String] =
    reader(ref) match
      case Left(ContextStrategy.NoMemory) => ZoomSource.message(log, ref)
      case other                          => other

  /** Sets the reader of the derived data after an update. */
  def setReader(read: String => Either[String, String]): Unit = reader = read

  /** The memory log of the session at the last update (`MemoryLog.messages`), for `search` and for `zoom("0.i")` of a
    * strategy with no memory (CODE_HARNESS_CONTEXT.md, 8.4, step 4).
    */
  @volatile private var log: Vector[MemoryMessage] = Vector.empty

  /** Sets the memory log after an update. */
  def setLog(messages: Vector[MemoryMessage]): Unit = log = messages

  /** The hits of `query` in the memory log (`MemorySearch`). The cell of this session reads them, so the texts name the
    * calls of the turn (`SearchOf.Own`).
    */
  def search(query: String): Either[String, String] = MemorySearch.search(log, query, SearchOf.Own)

/** What the memory of a turn tells a client (CODE_HARNESS_DESIGN.md, 7.1 and 10.6): the summaries of the memory tree
  * while an update builds them, the size of each projection for a call to the policy, and the tokens of that call
  * (CLI_SCREEN.md, 14.4). A host keeps the last values for a client that polls them. Each method must return at once. A
  * report of the summaries can come from each thread of the leaf calls, but the reports of one update come in order.
  * The default does nothing.
  */
trait MemoryProgress:

  /** `done` of the `total` summaries of an update ended. An update with summaries reports `0` first, then each end, and
    * then `summariesEnded`. An update with no summary reports nothing.
    */
  def summaries(done: Int, total: Int): Unit =
    val _ = (done, total)

  /** The summaries of an update ended, also after a failed or a stopped call. */
  def summariesEnded(): Unit = ()

  /** The size of the projection of a call to the policy (`Projection.size`), and the budget of the projection. */
  def projected(chars: Int, budget: Int): Unit =
    val _ = (chars, budget)

  /** The prompt and completion tokens of the last model call of a call to the policy, from the usage of its reply
    * (CLI_SCREEN.md, 14.4). A client shows the prompt tokens as the context of the model. A reply with no usage gives
    * no report.
    */
  def used(prompt: Long, completion: Long): Unit =
    val _ = (prompt, completion)

object MemoryProgress:

  /** A progress that tells nobody: a program call has no client. */
  val none: MemoryProgress = new MemoryProgress {}

/** The memory tree (CODE_HARNESS.md, 6; CODE_HARNESS_DESIGN.md, 7.1): the strategy of a long work session.
  *
  *   - `update` takes the stand-ins out of the memory (`Memory.withoutStandIns`) when the budget of the summaries has a
  *     call, appends the new messages of the journal (`MemoryLog`), and advances the view to `MemoryLog.beforeOpenTurn`
  *     with `View.advance` and at most `viewChars` characters (7.2, choice 10). The size of a part reads only the
  *     messages (`ViewLimit.lineChars`), and the view joins on `Memory.planned`, so a summary never changes the view.
  *     Then `update` builds only the nodes that the newest view of all the messages needs (`View.needed`, 7.2, choice
  *     9). These include each part of the view of the last reply, so each part has a line. Two updates give the same
  *     state as one update on the full journal. The rounds build each needed stand-in again. A node gets the line of
  *     the store for its key, or a new line: a message of 512 bytes or less is its own line, `compress` makes the line
  *     of a longer message, and `merge` makes the line of a node from the lines of its halves. The nodes of one round
  *     do not need each other, so their leaf calls run at the same time, at most `width` at a time. The new lines of
  *     each round go to the store with one `putAll`, so a long update keeps the rounds that it ended.
  *   - A leaf runs through `leafRunner`, so a hard stop cuts it, and each call spends one call of `summaries`, the
  *     budget of the summaries of the turn, apart from the model calls of the policy. A reply of `compress` or `merge`
  *     with more than `MemoryLine.MaxBytes` bytes gets exactly one call of the third leaf, `shorten`, with the reply as
  *     its input (7.2, choice 8). The `shorten` call runs in the task of the first call of its node, so the limit
  *     `width` stays. The reply of `shorten` is the line, and `MemoryLine.of` cuts it if it is still too long. A node
  *     never gets a second `shorten` call. A failed call gives the line of its source, and that line goes to the store,
  *     so a bad message does not block the session. The source of `compress` or `merge` is the message or the two
  *     lines, and the source of `shorten` is the first reply. A spent budget or a stop, also before or during a
  *     `shorten` call, gives the line of the source of the node as a stand-in (`Memory.standIns`). A node with a half
  *     that is a stand-in gets the line of its source as a stand-in too, with no leaf call. A stand-in never goes to
  *     the store, so the next update with a call in its budget builds the node again, with a leaf call or from the
  *     store.
  *   - Each leaf call has the adapter of the context in a `MarkerAdapter`, so the parse of its reply reads the markers
  *     with the rules of `PolicyAdapter.apart`: a near-marker of `line` or of the end, for example
  *     `[[ ## completed ##]]`, counts as the exact marker, and it is no part of the line (the live session de4b77a3 of
  *     2026-12-03).
  *   - Before its first round, `update` counts the leaf calls of its rounds. Then `progress` gets 0 of that total, each
  *     end of a leaf call, and the end of the update, also after a failed or a stopped call (10.6). A node with a
  *     `shorten` call is one summary in this count. An update with no leaf call reports nothing.
  *   - `project` gives the view its own room of at most `MemoryTree.room(viewChars)` characters, on top of the budget
  *     (7.2, choice 10), and never cuts or drops it, so the prompt cache keeps it. The view is the field memory, with
  *     `render`. The whole budget goes to the open turn, as the window strategy gives it. The view stays the same
  *     during a turn.
  *   - `zoom` gives the message of a node of level 0, or the lines of the two halves of a built node, each with its
  *     reference.
  *   - With a tail (7.3, choice 22), the newest turns that ended are not parts of the view. `tail` gives the limit of
  *     the tail at the time of a call, so a new model of the session applies to the next update. `update` advances the
  *     view only to the end of the turn before the tail (`MemoryTree.viewEnd`), and it builds only the nodes that this
  *     view needs. So a turn gets its summary calls when it leaves the tail, and not before. `project` puts the full
  *     messages of the turns after the view in the history, before the steps of the open turn (`Window.turnMessages`).
  *     They take at most `tail().chars` characters, on top of the budget and the room of the view. The view never goes
  *     back: after a larger limit, the tail starts at the end of the view. A limit of no characters gives no tail, and
  *     then each rule above holds as it is.
  */
final class MemoryTree(
    compress  : Predict[CompressInput, Summary],
    merge     : Predict[MergeInput, Summary],
    shorten   : Predict[ShortenInput, Summary],
    lines     : LineStore,
    viewChars : Int,
    leafRunner: PolicyRunner,
    summaries : () => Budget,
    width     : Int,
    progress  : MemoryProgress            = MemoryProgress.none,
    upTo      : Long                      = Long.MaxValue,
    readOnly  : Boolean                   = false,
    options   : () => DynamicValue.Record = () => DynamicValue.Record.empty,
    tail      : () => TailLimit           = () => TailLimit.none
) extends ContextStrategy:
  type D = MemoryState

  val name: StrategyName = StrategyName.MemoryTree

  def empty: MemoryState = MemoryState(Memory.empty, View.empty)

  /** The build number that the last update read (7.2, choice 3): the newest number of the store at its start, or the
    * number of its own last write. A `DerivedRead` records it.
    */
  @volatile private var pinned: Long = 0L

  /** The newest build number of the writes of this tree. */
  private val written = AtomicLong(0L)

  def update(journal: Vector[Logged], d: MemoryState)(using RuntimeContext): Either[DspyError, MemoryState] =
    // A tree that only reads makes no leaf call (7.2, choice 1). Each needed node with no line of the store gets a
    // stand-in, and each update takes the stand-ins out first, so a line that the builder stored since comes in.
    val budget = if readOnly then Budget(0) else summaries()
    // With a spent budget, a stand-in can only build as a stand-in again, so the stand-ins stay until the next turn.
    val kept = if readOnly || budget.check().isRight then Memory.withoutStandIns(d.memory) else d.memory
    // The update reads only the lines up to the newest build number at its start, so a line that the builder stores
    // during the update does not come into it (7.2, choice 3).
    val bound = lines.newest.min(upTo)
    val added = MemoryLog.messages(journal).drop(d.memory.log.size)
    val start = added.foldLeft(kept)(Memory.append)
    val shape = Memory.planned(start)
    val limit = ViewLimit.chars(viewChars)
    val full  = tail()
    val view  = View.advance(d.view, shape, limit, MemoryTree.viewEnd(journal, start.log, full))
    // With a tail, a turn gets its lines when it leaves the tail (7.3, choice 22). With no tail, the update builds
    // the lines of the newest view of all the messages (7.2, choice 9).
    val needed = View.needed(if full.chars > 0 then view else View.advance(view, shape, limit, start.log.size.toLong))
    // Each leaf call reads the markers of its reply with the rules of `PolicyAdapter.apart` (`MarkerAdapter`), and a
    // reply that the provider cut at its token limit is a failed call (`MarkerAdapter.whole`).
    val leaves = MarkerAdapter.leafContext(summon[RuntimeContext])
    val memory = counted(start, needed, bound)(count => settle(start, needed, budget, count, bound)(using leaves))
    pinned = bound.max(written.get).min(upTo)
    Right(MemoryState(memory, view))

  def project(journal: Vector[Logged], d: MemoryState, budget: Int): Projection =
    val open  = Window.openTurn(journal, budget)
    val shown = MemoryTree.rendered(d.memory, d.view)
    val view  = shown.map(_._2).mkString("\n")
    // The turns of the tail come before the steps of the open turn, in the order of the journal (7.3, choice 22).
    val ended = tailMessages(journal, d, budget)
    // The view is the field memory, and the history holds no line of it (CODE_HARNESS_DESIGN.md, 10.6). A view as a
    // first step of the history had an empty reply and the code None.
    open.copy(
      history = if ended.isEmpty then open.history else History(ended ++ open.history.messages),
      memory = if view.isEmpty then "" else s"${MemoryTree.Header}\n$view",
      memoryNodes = Some(shown.map(_._1))
    )

  /** The full messages of the turns that ended after the view of `d`: the tail (7.3, choice 22). The view ends at the
    * reply of a turn, so the number of the replies in its messages is the index of the first turn of the tail. Each
    * field is cut as a field of the open turn is (`Window.fieldChars`), so a turn keeps its messages when it ends. A
    * view that covers each turn that ended gives no message, with no read of the journal.
    */
  private def tailMessages(journal: Vector[Logged], d: MemoryState, budget: Int): Vector[DynamicValue.Record] =
    val covered = MemoryTree.replies(d.memory.log.take(d.view.upTo.min(Int.MaxValue.toLong).toInt))
    if covered >= MemoryTree.replies(d.memory.log) then Vector.empty
    else
      // The outputs that the tail cut when it passed its limit keep their short form (CODE_HARNESS_CONTEXT.md, 8.4).
      val limit = tail()
      val cut   = if limit.chars > 0 then Tail.fold(Window.turnSizes(journal, limit.field), limit).cut else 0
      Window.turnMessages(journal, covered, Window.fieldChars(budget), cut)

  /** The budget of the open turn, the room of the view (7.2, choice 10), and the limit of the tail (7.3, choice 22). */
  override def maxSize(budget: Int): Int = budget + MemoryTree.room(viewChars) + tail().chars

  /** The store of the lines, with the build number that the last update read (7.2, choice 3). */
  override def reads: Vector[(DerivationName, Long)] = Vector(DerivationName.Memory -> pinned)

  /** The text of the part `ref` of the memory: the message of a part of level 0, or the lines of its two halves with
    * their references. A part that the memory does not have, or a text that is not a reference, gives an error with the
    * parts that zoom (the parts of the view and of level 0), so the model can zoom one of them and go down, and does
    * not guess a reference.
    */
  override def zoom(d: MemoryState, ref: String): Either[String, String] =
    NodeId.parse(ref) match
      case None     => Left(MemoryTree.notReference(d.memory, d.view, ref))
      case Some(id) => (Memory.zoom(d.memory, id), id.halves) match
          case (Some(Left(message)), _)                    => Right(message.text)
          case (Some(Right((older, newer))), Some((a, b))) =>
            Right(s"[${a.ref}] ${older.text}\n[${b.ref}] ${newer.text}")
          case _ => Left(MemoryTree.noPart(d.memory, d.view, ref))

  /** Builds the ready nodes of `needed` in rounds until no node of `needed` is ready. The nodes of one round need only
    * the nodes of the rounds before, so their lines come at the same time, at most `width` at a time, and they build in
    * the order of `ready`. The new lines of each round go to the store with one `putAll`. A stand-in builds as a
    * stand-in.
    */
  @tailrec
  private def settle(m: Memory, needed: Set[NodeId], budget: Budget, count: SummaryCount, bound: Long)(using
      RuntimeContext
  ): Memory =
    val ready = Memory.ready(m).filter(needed)
    if ready.isEmpty then m
    else
      val made =
        inBatch(ready, width)(id => lineOf(m, id, budget, count, bound)).fold((_, error) => throw error, identity)
      val kept = made.flatMap(_.stored)
      if kept.nonEmpty then written.accumulateAndGet(lines.putAll(kept), math.max): Unit
      val grown = ready.zip(made).foldLeft(m) { case (acc, (id, MemoryTree.Made(line, _, standIn))) =>
        Memory.buildNode(acc, id, line, standIn)
      }
      settle(grown, needed, budget, count, bound)

  /** Runs `build` with the count of the leaf calls that `settle` makes from `m` for `needed` (`pending`), for
    * `progress`. The count closes after `build`, also after a throw, so a failed or a stopped call also ends the
    * summaries. A tree that only reads makes no leaf call, so it reports nothing.
    */
  private def counted(m: Memory, needed: Set[NodeId], bound: Long)(build: SummaryCount => Memory): Memory =
    val count = SummaryCount(if readOnly then 0 else pending(m, needed, bound), progress)
    try build(count)
    finally count.close()

  /** The number of leaf calls that `settle` makes from `m` for `needed`: each node of its rounds with no line of the
    * store and no short message. Each round builds each ready node of `needed`, so these rounds build the same nodes as
    * `settle`. They give each node a line of no text, so the count makes no leaf call. A node of a spent budget counts,
    * and it ends at once. A node with a half that is a stand-in also counts, and it ends at once.
    */
  private def pending(m: Memory, needed: Set[NodeId], bound: Long): Int =
    @tailrec
    def rounds(at: Memory, total: Int): Int =
      val ready = Memory.ready(at).filter(needed)
      if ready.isEmpty then total
      else
        val leaves = ready.count(id => known(at, id, Memory.key(at, id), bound).isEmpty)
        rounds(ready.foldLeft(at)((acc, id) => Memory.buildNode(acc, id, MemoryTree.NoLine)), total + leaves)
    rounds(m, 0)

  /** The line of the ready node `id`. The store comes first. A short message is its own line. Else the line comes from
    * a leaf call (`leafLine`), and `count` gets its end, also after a throw.
    */
  private def lineOf(m: Memory, id: NodeId, budget: Budget, count: SummaryCount, bound: Long)(using
      RuntimeContext
  ): MemoryTree.Made =
    val key = Memory.key(m, id)
    known(m, id, key, bound) match
      case Some(line) => MemoryTree.Made(line, None, standIn = false)
      case None       =>
        try leafLine(m, id, key, budget)
        finally count.ended()

  /** The line of `id` with no leaf call: the line of the store for `key` up to the build number `bound`, or a message
    * of `MemoryLine.MaxBytes` bytes or less as its own line. None for a node that needs a leaf call.
    */
  private def known(m: Memory, id: NodeId, key: Option[LineKey], bound: Long): Option[MemoryLine] =
    key.flatMap(lines.get(_, bound)).orElse(
      Option.when(id.level == 0)(sourceText(m, id)).filter(_.getBytes(UTF_8).length <= MemoryLine.MaxBytes)
        .map(MemoryLine.of)
    )

  /** The line of a leaf call for `id`, with the entry for the store with `key`, if any. The call spends one call of
    * `budget`. A reply of more than `MemoryLine.MaxBytes` bytes gets exactly one `shorten` call with the reply as its
    * input (`fitted`). The `shorten` call also spends one call of `budget`, and its reply is the line. `MemoryLine.of`
    * cuts a reply of `shorten` that is still too long, and no second `shorten` call comes. A failed call gives the line
    * of its source, for the store: the line of the source of the node, or the first reply for a failed `shorten` call.
    * A spent budget or a stop, also before or during the `shorten` call, gives the line of the source of the node as a
    * stand-in, not for the store, so the next update tries again with the first call. A node with a half that is a
    * stand-in gives a stand-in with no call and no spend, because the next update builds that half and this node again.
    */
  private def leafLine(m: Memory, id: NodeId, key: Option[LineKey], budget: Budget)(using
      RuntimeContext
  ): MemoryTree.Made =
    val fallback = MemoryLine.of(sourceText(m, id))
    val cut      = MemoryTree.Made(fallback, None, standIn = true)
    if Memory.onStandIn(m, id) || budget.spend().isLeft then cut
    else
      summarize(m, id) match
        case Right(text)                => fitted(text, key, budget, cut)
        case Left(PolicyRunner.Stopped) => cut
        case Left(_)                    => MemoryTree.Made(fallback, key.map(_ -> fallback), standIn = false)

  /** The line of `text`, the reply of a `compress` or `merge` call, with the entry for the store with `key`, if any. A
    * reply of `MemoryLine.MaxBytes` bytes or less is the line. A longer reply gets one `shorten` call with `text` as
    * its input, in the task of the first call, and the call spends one call of `budget`. `MemoryLine.of` of the reply
    * of `shorten` is the line, with no second call. A failed `shorten` call gives `MemoryLine.of(text)`, for the store.
    * A spent budget or a stop gives `standIn`, the line of the source of the node as a stand-in.
    */
  private def fitted(text: String, key: Option[LineKey], budget: Budget, standIn: MemoryTree.Made)(using
      RuntimeContext
  ): MemoryTree.Made =
    def kept(line: MemoryLine) = MemoryTree.Made(line, key.map(_ -> line), standIn = false)
    if text.getBytes(UTF_8).length <= MemoryLine.MaxBytes then kept(MemoryLine.of(text))
    else if budget.spend().isLeft then standIn
    else
      leafRunner.run(() => shorten(ShortenInput(text), options()).left.map(_.message)).map(_.output.line) match
        case Right(short)               => kept(MemoryLine.of(short))
        case Left(PolicyRunner.Stopped) => standIn
        case Left(_)                    => kept(MemoryLine.of(text))

  /** The text of a node with no leaf: its message, or the lines of its two halves. */
  private def sourceText(m: Memory, id: NodeId): String =
    Memory.zoom(m, id) match
      case Some(Left(message))         => message.text
      case Some(Right((older, newer))) => s"${older.text} ${newer.text}"
      case None                        => ""

  /** The line of a leaf for `id`: `compress` of its message, or `merge` of the lines of its halves. */
  private def summarize(m: Memory, id: NodeId)(using RuntimeContext): Either[String, String] =
    Memory.zoom(m, id) match
      case Some(Left(message)) => leafRunner.run(() =>
          compress(CompressInput(MemoryTree.compressSource(message.text)), options()).left.map(_.message)
        )
          .map(_.output.line)
      case Some(Right((older, newer))) => leafRunner.run(() =>
          merge(MergeInput(older.text, newer.text), options()).left.map(_.message)
        ).map(_.output.line)
      case None => Left(s"the node ${id.ref} has no source")

/** The count of the leaf calls of one update of the memory tree, for its progress (`MemoryTree.update`). A count of no
  * calls reports nothing. Else it reports 0 of `total` at the start, each end of a call, and the end of the update. The
  * leaf calls of one round end on their own threads, so `ended` and `close` hold the lock of the count, and the reports
  * come in order. After the close, a late end reports nothing, so a client sees no summaries after the update.
  */
private final class SummaryCount(total: Int, progress: MemoryProgress):
  private var done   = 0
  private var closed = false
  if total > 0 then progress.summaries(0, total)

  /** One more leaf call ended. */
  def ended(): Unit =
    synchronized {
      if !closed then
        done += 1
        progress.summaries(done, total)
    }

  /** The end of the update. */
  def close(): Unit =
    synchronized {
      if !closed && total > 0 then progress.summariesEnded()
      closed = true
    }

object MemoryTree:

  /** The default limit of a view, in characters (7.2, choice 10). The view of 200 parts of the large-view test took
    * 46,000 to 52,000 characters, and UniiChat uses 64 to 128 KB.
    */
  val DefaultViewChars = 100_000

  /** The most characters of a message that `compress` gets. */
  val MaxSource = 16_000

  /** The text of a message for a compress call: at most `MaxSource` units, with each character whole, because the text
    * goes to a model.
    */
  private[harness] def compressSource(text: String): String = textPrefix(text, MaxSource)

  /** The instructions of `compress`. */
  val compressInstructions: String =
    "Summarize the message in one line of at most 400 characters. Keep who wrote it, and each name, number, path, " +
      "decision and error."

  /** The instructions of `merge`. */
  val mergeInstructions: String =
    "Merge the two summary lines, the older one first, into one line of at most 400 characters. Keep who wrote each " +
      "part, and each name, number, path, decision and error that a later step can need."

  /** The instructions of `shorten` (7.2, choice 8). Its input is a reply of `compress` or `merge` that is too long. */
  val shortenInstructions: String =
    "Write the same content as the summary in one line of at most 400 characters. Keep who wrote each part, and " +
      "each name, number, path, decision and error."

  /** A memory tree with the three leaves of these instructions, the store `lines`, a view of at most `viewChars`
    * characters, the runner of the activation, the budget of the summaries of the turn, and at most `width` leaf calls
    * at a time. A program call has `PolicyRunner.Direct`. Each leaf request has the option bag that `options` gives at
    * the time of the request, so a new model of the session applies to the next summary (PROVIDERS.md, rule 7). It is
    * the option bag of the provider, for example `{"chat_template_kwargs": {"enable_thinking": false}}` for a model of
    * vLLM that reasons: a summary needs no reasoning, and the reasoning made a merge 50 times slower in the live run.
    * The tree reads only the lines of the store up to the build number `upTo` (7.2, choice 3), so a replay of a
    * `DerivedRead` reads the same lines. `tail` gives the limit of the tail at the time of a call (7.3, choice 22), and
    * the default is no tail.
    */
  def withLeaves(
      lines     : LineStore,
      viewChars : Int                       = DefaultViewChars,
      leafRunner: PolicyRunner              = PolicyRunner.Direct,
      summaries : () => Budget              = () => Budget(Int.MaxValue),
      width     : Int                       = 4,
      options   : () => DynamicValue.Record = () => DynamicValue.Record.empty,
      progress  : MemoryProgress            = MemoryProgress.none,
      upTo      : Long                      = Long.MaxValue,
      readOnly  : Boolean                   = false,
      tail      : () => TailLimit           = () => TailLimit.none
  ): MemoryTree =
    val compress = Signature.derived[CompressInput, Summary]("compress", compressInstructions)
    val merge    = Signature.derived[MergeInput, Summary]("merge", mergeInstructions)
    val shorten  = Signature.derived[ShortenInput, Summary]("shorten", shortenInstructions)
    MemoryTree(
      Predict(compress, name = Some("compress")),
      Predict(merge, name = Some("merge")),
      Predict(shorten, name = Some("shorten")),
      lines,
      viewChars,
      leafRunner,
      summaries,
      width.max(1),
      progress,
      upTo,
      readOnly,
      options,
      tail
    )

  /** The line that `pending` gives each node of its rounds. Only the set of the built nodes counts there. */
  private val NoLine: MemoryLine = MemoryLine.of("")

  /** The line of a ready node from `lineOf`, with the entry for the store, if any. `standIn` is true for the line of
    * the source after a stop or a spent budget, and for a node with a half that is a stand-in. A stand-in has no entry
    * for the store.
    */
  private final case class Made(line: MemoryLine, stored: Option[(LineKey, MemoryLine)], standIn: Boolean)

  /** The error of a zoom into the part `ref`, which the memory `m` does not have. It names the parts that zoom
    * (`parts`), so the model can zoom one of them and go down. A memory with no message gives an error that says so.
    */
  private[harness] def noPart(m: Memory, v: View, ref: String): String =
    parts(m, v).fold(s"the memory has no part $ref, because the memory is empty")(named =>
      s"the memory has no part $ref yet. $named"
    )

  /** The error of a zoom with `ref`, a text that is not a reference, for example a seq of the journal. It gives the
    * form of a reference and the parts that zoom (`parts`), so the model can zoom a part that exists.
    */
  private[harness] def notReference(m: Memory, v: View, ref: String): String =
    val form = s"$ref is not a reference of the memory. A reference is level.index, for example 3.5."
    parts(m, v).fold(s"$form The memory is empty.")(named => s"$form $named")

  /** The most parts of the view that an error names one by one. */
  private val NamedParts = 12

  /** The text that names the parts of `m` that zoom, and tells how to go down from them, or none for a memory with no
    * message. Each part of the view `v` has a line, and so do the nodes under it (`View.needed`), but a node above them
    * can have none (7.2, choice 9). So the text names the parts of the view, and the parts of level 0, which give the
    * messages.
    */
  private def parts(m: Memory, v: View): Option[String] =
    Option.when(m.log.nonEmpty) {
      val shown = v.parts.map(_.ref)
      val named =
        if shown.isEmpty then ""
        else if shown.size == 1 then s"The part of the view is ${shown.head}. "
        else if shown.size <= NamedParts then s"The parts of the view are ${shown.mkString(", ")}. "
        else
          s"The view has ${shown.size} parts, from ${shown.head} to ${shown.last}, and each line of the field memory " +
            "starts with its part. "
      val messages =
        if m.log.size == 1 then "0.0 gives the message" else s"0.0 to 0.${m.log.size - 1} give the messages"
      s"${named}A zoom of a part of level 1 or more shows its two halves with their references, and $messages. So " +
        "zoom a part of the view, and then zoom a half of it."
    }

  /** The characters of the field memory with a view of at most `viewChars` characters: the header, its newline and the
    * view.
    */
  def room(viewChars: Int): Int = Header.length + 1 + viewChars

  /** The first line of the field memory. The view holds the turns before the turns of the history: each turn before the
    * open turn, or with a tail (7.3, choice 22) each turn before the tail. So the text names the older turns, and it is
    * true in the two cases.
    */
  val Header: String =
    "The memory of the older turns of this session, oldest first. Each line is [ref] summary. Read a part with " +
      "zoom(ref)."

  /** The number of the replies in `log`: one for each turn that ended (`MemoryLog.messages`). */
  private def replies(log: Vector[MemoryMessage]): Int = log.count(_.kind == MessageKind.Reply)

  /** The number of the messages of `log` that the view covers, for the journal `journal` of `log` and the limit `tail`
    * (7.3, choice 22): the messages up to and with the reply of the turn before the tail (`Tail.start` of
    * `Window.turnSizes`), or 0 when each turn that ended is in the tail. With no tail, and for a program call, it is
    * `MemoryLog.beforeOpenTurn`: each message before the open turn.
    */
  private[harness] def viewEnd(journal: Vector[Logged], log: Vector[MemoryMessage], tail: TailLimit): Long =
    val sizes = if tail.chars > 0 then Window.turnSizes(journal, tail.field) else Vector.empty
    if sizes.isEmpty then MemoryLog.beforeOpenTurn(journal)
    else
      val first = Tail.fold(sizes, tail).first
      // The reply of a turn is its last message, so the view ends after the reply of the turn `first - 1`.
      if first == 0 then 0L
      else
        log.iterator.zipWithIndex.collect { case (message, at) if message.kind == MessageKind.Reply => at + 1L }
          .drop(first - 1).nextOption().getOrElse(0L)

  /** The text of a view: one line for each part, `[ref] line`, oldest first (`View.line`). A newline of a line becomes
    * a space, so each part is one line of the text. A part with no built line gives none.
    */
  def render(m: Memory, v: View): String = rendered(m, v).map(_._2).mkString("\n")

  private def rendered(m: Memory, v: View): Vector[(NodeId, String)] =
    v.parts.flatMap(id => View.line(m, id).map(id -> _))
