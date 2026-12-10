package dspy4s.harness

import dspy4s.core.contracts.{DynamicValues, RuntimeContext}
import dspy4s.harness.kernel.*
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAllNoShrink
import zio.blocks.schema.{DynamicValue, PrimitiveValue}

import java.util.concurrent.{CompletableFuture, TimeUnit, TimeoutException}
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** The laws of the prefix summary (CODE_HARNESS_CONTEXT.md, 8.1, rules 4 and 5, and 8.4, step 3): the newest turns stay
  * in full, and one summary takes the place of the turns that leave the tail.
  */
class PrefixSummaryLaws extends ScalaCheckSuite:

  private val request = RequestId("FAKE-REQUEST")

  /** A chat turn: the message `message <n>` with the text `said` after it, a cell with the output `output`, and the
    * reply `reply <n>`.
    */
  private def turn(n: Int, output: String, said: String = ""): Vector[Entry] =
    Vector(
      Entry.Input(request, s"message <$n>$said", Map.empty, Source.User),
      Entry.TurnStarted,
      Entry.StepStarted(0),
      Entry.Acted("", s"look <$n>", Some(s"println($n)")),
      Entry.Observed(output, CellOutcome.Ok, Map.empty),
      Entry.StepStarted(1),
      Entry.Acted("", s"reply <$n>", None),
      Entry.TurnEnded(TurnOutcome.Replied(s"reply <$n>"))
    )

  private def output(n: Int, chars: Int): String = s"out-start <$n> " + ("x" * chars) + s" out-end <$n>"

  private def logOf(entries: Vector[Entry]): Vector[Logged] =
    Support.logOf(1000L, (Entry.Activated(SessionTree.versions, Support.config(TurnKind.Chat)) +: entries)*)

  private def chat(turns: Int, out: Int => String): Vector[Logged] =
    logOf((0 until turns).toVector.flatMap(n => turn(n, out(n))))

  private def withOpen(journal: Vector[Logged], extra: Vector[Entry], k: Int): Vector[Logged] =
    journal ++ Support.logOf(5000L, extra.take(k)*).map(l => l.copy(seq = l.seq + journal.size))

  /** The journal of `n` turns that ended, and the start of the turn `n`. */
  private def session(n: Int): Vector[Logged] = withOpen(chat(n, output(_, 900)), turn(n, "short"), 3)

  /** A summary model. The summary names the newest reference of its input, and the count of the calls. */
  private def summarizer(reply: String => String =
    text => s"S(${"""\[0\.\d+\]""".r.findAllIn(text).toVector.last})"): RequestLm =
    RequestLm(text => Right(s"[[ ## summary ## ]]\n${reply(text)}\n\n[[ ## completed ## ]]"))

  private def inputs(lm: RequestLm): Vector[String] =
    lm.requests.asScala.toVector.map(_.messages.flatMap(_.text).mkString("\n"))

  private def strings(value: DynamicValue): Vector[String] =
    value match
      case DynamicValue.Primitive(PrimitiveValue.String(s)) => Vector(s)
      case record: DynamicValue.Record                      => DynamicValues.recordEntries(record).flatMap((_, v) => strings(v))
      case sequence: DynamicValue.Sequence                  => sequence.elements.toVector.flatMap(strings)
      case _                                                => Vector.empty

  private def historyOf(p: Projection): String = p.history.messages.flatMap(strings).mkString("\n")

  private val limit = TailLimit(8_000, 5_000)

  /** The calls of an update that makes its own calls, with no limit of calls, and the failed calls `failures`. */
  private def own(failures: FailedCalls = FailedCalls()): SummaryCalls =
    SummaryCalls.Own(PolicyRunner.Direct, () => Budget(Int.MaxValue), failures)

  /** A strategy that only reads the store, as the turn of a work session. */
  private def viewOf(store: SummaryStore, tail: () => TailLimit = () => limit): PrefixSummary =
    PrefixSummary.withLeaf(store, tail, SummaryCalls.ReadOnly(FailedCalls()))

  private def strategy(store: SummaryStore = SummaryStore.fresh(), chars: Int = 12_000): PrefixSummary =
    PrefixSummary.withLeaf(store, () => limit, own(), summaryChars = chars)

  private def updated(s: PrefixSummary, journal: Vector[Logged], from: PrefixState)(using RuntimeContext): PrefixState =
    s.update(journal, from).fold(e => fail(e.message), identity)

  /** The states of the turns 1 to `turns`, each after the update of its journal. */
  private def run(s: PrefixSummary, turns: Int)(using RuntimeContext): Vector[(Vector[Logged], PrefixState)] =
    (1 to turns).foldLeft(Vector.empty[(Vector[Logged], PrefixState)]) { (done, n) =>
      val journal = session(n)
      done :+ (journal -> updated(s, journal, done.lastOption.fold(s.empty)(_._2)))
    }

  private def first(journal: Vector[Logged]): Int = Tail.fold(Window.turnSizes(journal, limit.field), limit).first

  /** A store that counts its writes, a put or a link. With `links = false`, it keeps no link, as a store of a build
    * before the links.
    */
  private final class Counted(inner: SummaryStore, links: Boolean = true) extends SummaryStore:
    val writes                                       = AtomicInteger(0)
    def get(key        : String): Option[Summarized] = inner.get(key)
    def moveAfter(place: ChainPlace): Option[Int]    = if links then inner.moveAfter(place) else None
    def put(key: String, result: Summarized): Unit   =
      writes.incrementAndGet(): Unit
      inner.put(key, result)
    def link(place: ChainPlace, first: Int): Unit =
      writes.incrementAndGet(): Unit
      if links then inner.link(place, first)

  /** The value of `body` on a thread of its own, or a failure after 10 seconds. So a walk that does not end fails its
    * law, and the suite goes on.
    */
  private def bounded[A](body: => A): A =
    val result = CompletableFuture[Try[A]]()
    val thread = Thread(() => result.complete(Try(body)): Unit)
    thread.setDaemon(true)
    thread.start()
    try result.get(10, TimeUnit.SECONDS).get
    catch case _: TimeoutException => fail("the update did not end in 10 seconds")

  test("Prefix summary: below the limit of the tail, each turn is in full, with no summary call and no memory") {
    val lm = summarizer()
    Models.withModel(lm) {
      val s       = strategy()
      val journal = session(3)
      val p       = s.project(journal, updated(s, journal, s.empty), 40_000)
      (0 until 3).foreach(k => assert(historyOf(p).contains(s"out-end <$k>"), s"turn $k"))
      assertEquals(p.memory, "")
      assertEquals(lm.requests.size, 0)
    }
  }

  test(
    "Prefix summary: with the default limits, the tail keeps the end of a long output and a message heard after it"
  ) {
    // Finding 2 of the review of 2026-12-09. The default limit of a cell output is 16,000 characters, but the tail cut
    // an output and the messages after it as one text to an eighth of the budget (5,000 characters). The prefix
    // summary is the default strategy of a work session.
    val limits = HarnessLimits()
    val tail   = limits.tail(None, PrefixSummary.room(PrefixSummary.DefaultSummaryChars))
    val report = "FAKE-JOB-REPORT: the job j1 ended."
    val long   = output(0, 15_000)
    assert(long.length <= limits.maxObservation, long.length.toString)
    // The report comes after the cell of step 0, so step 1 heard it.
    val first   = turn(0, long).patch(5, Vector(Entry.Input(request, report, Map.empty, Source.Harness)), 0)
    val journal = withOpen(logOf(first), turn(1, "short"), 3)
    val lm      = summarizer()
    Models.withModel(lm) {
      val s       = PrefixSummary.withLeaf(SummaryStore.fresh(), () => tail, own())
      val history = historyOf(s.project(journal, updated(s, journal, s.empty), limits.budget))
      assert(history.contains("out-start <0>"), "the tail does not hold the turn that ended")
      assert(history.contains(s"The harness wrote: $report"), "the tail lost the message heard after the output")
      assert(history.contains("out-end <0>"), "the tail lost the end of the output")
      assertEquals(lm.requests.size, 0)
    }
  }

  test("Prefix summary: the turns that leave the tail get one call, and the summary is the field memory") {
    val lm = summarizer()
    Models.withModel(lm) {
      val s      = strategy()
      val states = run(s, 30)
      val moves  = states.map((j, _) => first(j)).distinct.count(_ > 0)
      assert(moves > 2, s"the tail moved $moves times")
      assertEquals(lm.requests.size, moves)
      states.foreach { (journal, d) =>
        assertEquals(d.covered, first(journal))
        val p = s.project(journal, d, 40_000)
        (0 until d.covered).foreach(k => assert(!historyOf(p).contains(s"look <$k>"), s"turn $k"))
        (d.covered until first(journal).max(d.covered)).foreach(k => assert(historyOf(p).contains(s"look <$k>")))
        if d.covered > 0 then assert(p.memory.startsWith(PrefixSummary.Header) && p.memory.contains(d.summary))
        assert(p.size <= s.maxSize(40_000), s"${p.size}")
      }
    }
  }

  test("Prefix summary: each call reads the summary before it and the messages that leave, with their references") {
    val lm = summarizer()
    Models.withModel(lm) {
      val states = run(strategy(), 30)
      val calls  = inputs(lm)
      val shown  = states.map(_._2.summary).filter(_.nonEmpty).distinct
      assert(calls.size >= 2)
      // The second call reads the summary of the first.
      assert(calls(1).contains(shown.head), calls(1))
      // The messages of the first turn have the references from 0.0.
      assert(calls.head.contains("[0.0] The person wrote: message <0>"), calls.head)
      assert(calls.head.contains("out-end <0>"), calls.head)
    }
  }

  test("Prefix summary: a summary that is too long is refused, and the field memory names the references") {
    val lm = summarizer(_ => "y" * 20_000)
    Models.withModel(lm) {
      val s            = strategy(chars = 12_000)
      val (journal, d) = run(s, 30).last
      assertEquals(d.summary, "")
      assert(d.dropped.nonEmpty)
      val p = s.project(journal, d, 40_000)
      assert(p.memory.contains("left with no summary"), p.memory)
      assert(p.memory.contains(s"0.${d.dropped.head._1} to"), p.memory)
      assert(!p.memory.contains("yyyy"), p.memory)
    }
  }

  test("Prefix summary: a reply cut at its token limit is refused, and the field memory names the references") {
    val cut = RequestLm(
      _ => Right("[[ ## summary ## ]]\nThe person's earlier request began \u201cex"),
      finish = _ => Some("length")
    )
    Models.withModel(cut) {
      val s            = strategy()
      val (journal, d) = run(s, 30).last
      assertEquals(d.summary, "")
      assert(d.dropped.nonEmpty)
      val p = s.project(journal, d, 40_000)
      assert(p.memory.contains("left with no summary"), p.memory)
      assert(!p.memory.contains("earlier request began"), p.memory)
    }
  }

  test("Prefix summary: a reply cut at its token limit makes one call, with no JSON fallback call") {
    val cut = RequestLm(_ => Right("[[ ## summary ## ]]\nFAKE-CUT"), finish = _ => Some("length"))
    Models.withModel(cut) {
      val (_, d) = run(strategy(), 30).last
      assert(d.dropped.nonEmpty)
      // Each move with no summary is one range of `dropped`, and the move made one call.
      assertEquals(cut.requests.size, d.dropped.size)
      assert(inputs(cut).forall(!_.contains("JSON")), inputs(cut).mkString("\n---\n"))
    }
  }

  test("Prefix summary: a failed call keeps no result, the turns wait with a note, and the next update calls again") {
    val fails   = RequestLm(_ => Left("the provider failed"))
    val store   = SummaryStore.fresh()
    val s       = strategy(store)
    val journal = session(30)
    // Fewer failed calls than the limit of one key (the review of 2026-12-09, finding 9).
    assert(PrefixSummary.MaxFailedCalls >= 2, PrefixSummary.MaxFailedCalls.toString)
    val tries = PrefixSummary.MaxFailedCalls - 1
    val d     = Models.withModel(fails)(Vector.fill(tries)(updated(s, journal, s.empty))).last
    assertEquals(d.summary, "")
    assertEquals(d.dropped, Vector.empty)
    assert(d.pending.nonEmpty, d.toString)
    assertEquals(d.covered, first(journal))
    // Each update tried the first move again. A move with no result gets no link.
    assertEquals(fails.requests.size, tries)
    assertEquals(store.moveAfter(ChainPlace.of(0, "")), None)
    val p = s.project(journal, d, 40_000)
    assert(p.memory.contains("their summary is not ready"), p.memory)
    // When the provider works again, the next update makes the summaries, and nothing waits.
    val lm    = summarizer()
    val after = Models.withModel(lm)(updated(s, journal, d))
    assertEquals(after.pending, None)
    assert(after.summary.nonEmpty, after.toString)
  }

  test("Prefix summary: an update that reads many turns at one time gets the summaries of the updates turn by turn") {
    // With one limit of the tail, the chain of the moves depends only on the journal, so a reopen after many turns and
    // a builder find the calls of the updates turn by turn in the store.
    val lm      = summarizer()
    val store   = SummaryStore.fresh()
    val (j, d)  = Models.withModel(lm)(run(strategy(store), 30).last)
    val calls   = lm.requests.size
    val other   = summarizer()
    val oneTime = Models.withModel(other)(updated(strategy(), j, strategy().empty))
    assertEquals(oneTime.summary, d.summary)
    assertEquals(oneTime.covered, d.covered)
    assertEquals(other.requests.size, calls)
    // With the store of the updates turn by turn, the update makes no call.
    val again = summarizer()
    assertEquals(Models.withModel(again)(updated(strategy(store), j, strategy().empty)).summary, d.summary)
    assertEquals(again.requests.size, 0)
  }

  test("Prefix summary: a read-only update makes no call, and it reads the summaries that the builder stores") {
    val lm       = summarizer()
    val store    = SummaryStore.fresh()
    val readOnly = viewOf(store)
    val journal  = session(30)
    Models.withModel(lm) {
      val before = updated(readOnly, journal, readOnly.empty)
      assertEquals(lm.requests.size, 0)
      assertEquals(before.summary, "")
      assertEquals(before.covered, first(journal))
      assert(before.pending.nonEmpty, before.toString)
      assert(readOnly.project(journal, before, 40_000).memory.contains("not ready"))
      // The builder makes the calls with a strategy that can call, and puts the results in the same store.
      PrefixBuilder(strategy(store)).build(journal)
      assert(lm.requests.size > 0)
      val after = updated(readOnly, journal, before)
      assertEquals(after.pending, None)
      assert(after.summary.nonEmpty, after.toString)
      assertEquals(after.summary, updated(strategy(store), journal, strategy().empty).summary)
    }
  }

  test("Prefix summary: the store keeps each summary, so the same journal again makes no call") {
    val lm    = summarizer()
    val store = SummaryStore.fresh()
    Models.withModel(lm) {
      val once  = run(strategy(store), 30).last._2
      val calls = lm.requests.size
      val again = run(strategy(store), 30).last._2
      assertEquals(again, once)
      assertEquals(lm.requests.size, calls)
    }
  }

  test("Prefix summary: between two moves, a turn adds messages at the end of the history, and the memory stays") {
    Models.withModel(summarizer()) {
      val s      = strategy()
      val states = run(s, 30)
      val kept   = states.zip(states.tail).count { case ((j1, d1), (j2, d2)) =>
        // The state of the tail holds the turns that left and the cut outputs (`Tail.fold`).
        val same = Tail.fold(Window.turnSizes(j1, limit.field), limit) ==
          Tail.fold(Window.turnSizes(j2, limit.field), limit)
        if same then
          val (a, b) = (s.project(j1, d1, 40_000), s.project(j2, d2, 40_000))
          assertEquals(a.memory, b.memory)
          val before = a.history.messages.size - 3
          assertEquals(b.history.messages.take(before), a.history.messages.take(before))
        same
      }
      assert(kept > 5, s"$kept")
    }
  }

  test("Prefix summary: zoom reads each message of the log, and names the range of a wrong reference") {
    Models.withModel(summarizer()) {
      val s      = strategy()
      val (_, d) = run(s, 12).last
      assert(s.zoom(d, "0.0").exists(_.contains("message <0>")))
      val cell = d.log.indexWhere(_.kind == MessageKind.Cell)
      assert(s.zoom(d, s"0.$cell").exists(_.contains("out-end <0>")))
      assert(s.zoom(d, "3.1").left.exists(_.contains(s"0.0 to 0.${d.log.size - 1}")))
      assert(s.zoom(d, s"0.${d.log.size}").isLeft)
    }
  }

  // ── A change of the limit of the tail (the review of 2026-12-09, findings 3 and 15) ──

  /** A case of a change of the limit of the tail. The turn `i` has a message with `said(i)` more characters and an
    * output of `outputs(i)` characters. The first `turns` turns end before the change, and `later` turns end after it.
    * `a` and `b` are the limits before and after the change, in percents of the least size of the first `turns` turns
    * (each output in its short form).
    */
  private final case class Change(said: Vector[Int], outputs: Vector[Int], turns: Int, later: Int, a: Int, b: Int)

  /** The cases of a change of the limit, with a limit `b` smaller than `a` when `smaller` is true, else larger. The
    * limit `a` is below the least size of the turns before the change, so the start of the tail moved at least one time
    * at `a`. All the turns have less than `PrefixSummary.MaxSource` characters, so the source of a call holds each
    * message of its turns.
    */
  private def changes(smaller: Boolean): Gen[Change] =
    for
      turns   <- Gen.choose(8, 16)
      later   <- Gen.choose(0, 3)
      said    <- Gen.listOfN(turns + later, Gen.choose(300, 1_200)).map(_.toVector)
      outputs <- Gen.listOfN(turns + later, Gen.choose(0, 1_500)).map(_.toVector)
      a       <- Gen.choose(10, 60)
      b       <- if smaller then Gen.choose(5, a - 1) else Gen.choose(a + 1, 200)
    yield Change(said, outputs, turns, later, a, b)

  /** The journal of the first `n` turns of `c`, and the first `k` entries of the turn `n`. */
  private def journalOf(c: Change, n: Int, k: Int = 3): Vector[Logged] =
    val ended = logOf((0 until n).toVector.flatMap(i => turn(i, output(i, c.outputs(i)), " " + "w" * c.said(i))))
    withOpen(ended, turn(n, "short"), k)

  /** The limits `a` and `b` of `c` in characters. */
  private def limitsOf(c: Change): (TailLimit, TailLimit) =
    val least = Window.turnSizes(journalOf(c, c.turns), limit.field).map(t => t.at(t.outputs)).sum
    (TailLimit(least * c.a / 100, limit.field), TailLimit(least * c.b / 100, limit.field))

  /** The turns and the short outputs of the history of `p`, as a short text for a failed assertion. */
  private def shape(p: Projection): String =
    val text  = historyOf(p)
    val turns = """look <(\d+)>""".r.findAllMatchIn(text).map(_.group(1)).toVector
    val short = "characters of this output were left out".r.findAllIn(text).size
    s"the turns ${turns.mkString(", ")} with $short short outputs"

  /** The law of finding 3 of the review of 2026-12-09 for the case `c`: after the change of the limit, each summary of
    * the chain in the store stays in use. Each update walked the moves of the tail from the first turn with the limit
    * of now, and the key of each move holds the summary before it. So after a change of the limit (an overflow, a model
    * with a smaller window, a reopen), no key of the store matched: the memory said that the whole prefix was not
    * ready, and the builder summarized it again. A smaller limit must add moves after the stored chain, and a larger
    * limit must not undo a stored move.
    */
  private def keepsStored(c: Change): Unit =
    val (a, b)   = limitsOf(c)
    val store    = SummaryStore.fresh()
    val tail     = AtomicReference(a)
    val builder  = PrefixSummary.withLeaf(store, () => tail.get, own())
    val turnView = viewOf(store, () => tail.get)
    // The builder makes the chain of the limit `a`, and the store keeps each summary of it.
    val stored = Models.withModel(summarizer())(updated(builder, journalOf(c, c.turns), builder.empty))
    assert(stored.covered > 0 && stored.pending.isEmpty && stored.summary.nonEmpty, stored.toString)
    // The first message of the log after the turns of the stored chain.
    val end     = PrefixSummary.span(stored.log, 0, stored.covered)._2
    val journal = journalOf(c, c.turns + c.later)
    val change  = s"the change of the limit from ${a.chars} to ${b.chars} characters"
    tail.set(b)
    val lm = summarizer()
    Models.withModel(lm) {
      // A turn reads the store with the limit `b`: each turn of the stored chain keeps its summary.
      val read = updated(turnView, journal, turnView.empty)
      assert(
        read.pending.forall(_._1 >= end),
        s"after $change, the messages ${read.pending.fold("")((from, until) => s"0.$from to 0.${until - 1}")} " +
          s"wait for a summary, and the store holds the summary of the messages 0.0 to 0.${end - 1}"
      )
      assert(
        read.covered >= stored.covered,
        s"after $change, the turns that left went from ${stored.covered} to ${read.covered}"
      )
      assertEquals(read.summary, stored.summary, s"the summary in use after $change")
      // The builder with the limit `b` makes no call for a turn of the stored chain.
      val built = updated(builder, journal, builder.empty)
      val again = inputs(lm).flatMap(text => (0 until stored.covered).filter(j => text.contains(s"message <$j> ")))
      assertEquals(again.distinct, Vector.empty, s"the turns of the stored chain in the summary calls after $change")
      assert(built.covered >= stored.covered && built.pending.isEmpty, built.toString)
      // After the builder, a turn reads the state of the builder.
      assertEquals(updated(turnView, journal, turnView.empty), built)
    }

  for (size, smaller) <- Vector("smaller" -> true, "larger" -> false) do
    property(
      s"Prefix summary: a change of the limit of the tail keeps each stored summary of the chain: a $size limit"
    ) {
      forAllNoShrink(changes(smaller))(keepsStored)
    }

  property("Prefix summary: each step of a turn projects with the limit of the tail of the update of the turn") {
    // Finding 15 of the review of 2026-12-09. The update of the first step of a turn sets the turns that left with the
    // limit of the tail of that time, and `project` read the limit again at each step. A `ModelChanged` during a turn
    // changes the limit, so a later step mixed the cut outputs of the new limit with the turns of the old limit.
    forAllNoShrink(Gen.oneOf(changes(smaller = true), changes(smaller = false))) { c =>
      val (a, b) = limitsOf(c)
      val tail   = AtomicReference(a)
      val s      = PrefixSummary.withLeaf(SummaryStore.fresh(), () => tail.get, own())
      val fixed  = PrefixSummary.withLeaf(SummaryStore.fresh(), () => a, own())
      Models.withModel(summarizer()) {
        val d = updated(s, journalOf(c, c.turns), s.empty)
        assertEquals(d.limit, a, "the limit of the tail in the state of the update")
        // The second step of the same turn, after a change of the limit.
        val step = journalOf(c, c.turns, 6)
        tail.set(b)
        val (got, want) = (s.project(step, d, 40_000), fixed.project(step, d, 40_000))
        val change      = s"the change of the limit from ${a.chars} to ${b.chars} characters during the turn"
        assertEquals(shape(got), shape(want), s"the history of the second step after $change")
        assert(historyOf(got) == historyOf(want), s"the history of the second step after $change")
        assertEquals(got.memory, want.memory)
      }
    }
  }

  test("Prefix summary: a stored link counts only from its own place, forward, and within the turns that ended") {
    // A link back to its place can make the walk run forever, and a link past the turns that ended would take turns
    // that did not end out of the history. A link from the place of another summary, for example of an older build,
    // does not hold the summary of this chain. Such a link is no link: the walk takes the moves of the limit.
    val journal = session(30)
    val clean   = summarizer()
    val want    = Models.withModel(clean)(updated(strategy(), journal, strategy().empty))
    val ended   = Window.turnSizes(journal, limit.field).size
    val bad     = Vector(ChainPlace.of(0, "") -> 0, ChainPlace.of(0, "") -> (ended + 1), ChainPlace.of(0, "FAKE") -> ended)
    for (place, move) <- bad do
      val store = SummaryStore.fresh()
      store.link(place, move)
      val lm  = summarizer()
      val got = Models.withModel(lm)(bounded(updated(strategy(store), journal, strategy().empty)))
      assertEquals(got, want, s"the link to the move $move")
      assertEquals(inputs(lm), inputs(clean), s"the summary calls with the link to the move $move")
  }

  test(
    "Prefix summary: the walk follows a stored link before the moves of the limit, also when its result is missing"
  ) {
    // The review of 2026-12-09, finding 3: the stored chain comes first. Here the store links the first place to the
    // move of all the turns that ended, which no move of the limit gives, and the store has no result for it.
    val journal = session(30)
    val ended   = Window.turnSizes(journal, limit.field).size
    assert(first(journal) < ended, s"the start of the tail is ${first(journal)}")
    val store = SummaryStore.fresh()
    store.link(ChainPlace.of(0, ""), ended)
    val lm = summarizer()
    Models.withModel(lm) {
      // A read-only update waits for the summary of the linked move: all the turns that ended left the history.
      val read = updated(viewOf(store), journal, strategy().empty)
      assertEquals(read.covered, ended)
      assertEquals(read.pending, Some(0L -> PrefixSummary.span(read.log, 0, ended)._2))
      assertEquals(lm.requests.size, 0)
      // An update that can call makes the summary of the linked move, with one call.
      val built = updated(strategy(store), journal, strategy().empty)
      assertEquals((built.covered, built.pending), (ended, None))
      assertEquals(lm.requests.size, 1)
      assert(inputs(lm).head.contains("out-end <0>") && inputs(lm).head.contains(s"out-end <${ended - 1}>"))
    }
  }

  test(
    "Prefix summary: a store with results and no links gives the chain of the limit, and only the builder links it"
  ) {
    // A session file of an older build has the results of its summaries and no link. The walk of the limit of now
    // finds the results of that limit. A read-only update writes nothing, and the builder links each move.
    val journal = session(30)
    val store   = SummaryStore.fresh()
    val made    =
      Models.withModel(summarizer())(updated(strategy(Counted(store, links = false)), journal, strategy().empty))
    val lm = summarizer()
    Models.withModel(lm) {
      val reader = Counted(store)
      val read   = updated(viewOf(reader), journal, strategy().empty)
      assertEquals(read, made)
      assertEquals(reader.writes.get, 0, "the writes of a read-only update")
      val builder = Counted(store)
      assertEquals(updated(strategy(builder), journal, strategy().empty), made)
      assertEquals(lm.requests.size, 0)
      val moves = Tail.starts(Window.turnSizes(journal, limit.field), limit).map(_.first).distinct.count(_ > 0)
      assertEquals(builder.writes.get, moves, "the links of the builder")
      assertEquals(
        store.moveAfter(ChainPlace.of(0, "")),
        Some(Tail.starts(Window.turnSizes(journal, limit.field), limit)
          .map(_.first).find(_ > 0).getOrElse(0))
      )
    }
  }

  // ── The outcome of a summary call (the review of 2026-12-09, findings 9 and 11) ──

  test(
    "Prefix summary: the failed calls for one input stop at MaxFailedCalls, and then its turns leave with no summary"
  ) {
    // Finding 9 of the review of 2026-12-09. A call that failed for a reason other than a cut stored nothing, and the
    // walk stopped at its move. The builder of a work session walks the chain after each commit, so a failure that
    // comes again for the same input (options that the provider refuses, a content filter, an overflow of the summary
    // request) made one call in each build with no end, and the later moves waited for ever.
    val fails    = RequestLm(_ => Left("FAKE-FAILURE"))
    val store    = SummaryStore.fresh()
    val failures = FailedCalls()
    val builder  = PrefixSummary.withLeaf(store, () => limit, own(failures))
    val journal  = session(30)
    val moves    = Tail.starts(Window.turnSizes(journal, limit.field), limit).map(_.first).distinct.count(_ > 0)
    assert(moves >= 2, s"the tail moved $moves times")
    Models.withModel(fails) {
      // Each build walks the whole chain of the same journal, as the builder does after each commit of one turn.
      val builds = moves * PrefixSummary.MaxFailedCalls + 3
      val states = Vector.fill(builds)(updated(builder, journal, builder.empty))
      val tries  = inputs(fails).groupMapReduce(identity)(_ => 1)(_ + _).values.toVector.sorted.reverse
      assert(
        tries.max <= PrefixSummary.MaxFailedCalls,
        s"$builds builds made ${tries.sum} calls; the calls for each input: ${tries.mkString(", ")}; the limit for " +
          s"one input is ${PrefixSummary.MaxFailedCalls}"
      )
      // After the limit of a move, the walk went on: each move got the calls of the limit, and no more.
      assertEquals(tries, Vector.fill(moves)(PrefixSummary.MaxFailedCalls), "the calls for each input")
      // The build of the last failed call of a key goes on to the next move at once.
      val last = states(PrefixSummary.MaxFailedCalls - 1)
      assertEquals(last.dropped.headOption.map(_._1), Some(0L), s"the build of the last failed call: $last")
      val d = states.last
      assertEquals((d.covered, d.pending, d.summary), (first(journal), None, ""))
      // A key past the limit gets no result and no link, so the next activation tries it again.
      assertEquals(store.moveAfter(ChainPlace.of(0, "")), None, "the link of a key past the limit")
      val p = builder.project(journal, d, 40_000)
      assert(p.memory.contains("left with no summary"), p.memory)
      assert(!p.memory.contains("not ready"), p.memory)
      // A turn of the same activation reads the same state, and one more build makes no call.
      val view = PrefixSummary.withLeaf(store, () => limit, SummaryCalls.ReadOnly(failures))
      assertEquals(updated(view, journal, view.empty), d)
      val calls = fails.requests.size
      assertEquals(updated(builder, journal, builder.empty), d)
      assertEquals(fails.requests.size, calls, "the calls of one more build")
    }
  }

  test("Prefix summary: a stopped call and a spent budget are no failure, so the turns wait for a later update") {
    // The review of 2026-12-09, finding 9: only a failed call counts toward MaxFailedCalls. A stop (for example the
    // close of a builder) or a spent budget of a turn must not make the turns leave with no summary.
    val journal  = session(30)
    val store    = SummaryStore.fresh()
    val failures = FailedCalls()
    val stops    = new PolicyRunner:
      def run[A](call: () => Either[String, A]): Either[String, A] = Left(PolicyRunner.Stopped)
    val times = PrefixSummary.MaxFailedCalls + 2
    val lm    = summarizer()
    Models.withModel(lm) {
      val sources = Vector(
        "a stopped call" -> SummaryCalls.Own(stops, () => Budget(Int.MaxValue), failures),
        "a spent budget" -> SummaryCalls.Own(PolicyRunner.Direct, () => Budget(0), failures)
      )
      for (name, calls) <- sources do
        val s = PrefixSummary.withLeaf(store, () => limit, calls)
        val d = Vector.fill(times)(updated(s, journal, s.empty)).last
        assertEquals((d.dropped, d.summary), (Vector.empty, ""), s"after $times updates with $name")
        assert(d.pending.nonEmpty, s"after $times updates with $name: $d")
        assert(s.project(journal, d, 40_000).memory.contains("not ready"), s"the memory after $name")
      assertEquals(lm.requests.size, 0, "the model calls with a stop and with a spent budget")
      // An update that can call, with the same failed calls, makes the summaries.
      val after = updated(PrefixSummary.withLeaf(store, () => limit, own(failures)), journal, strategy().empty)
      assertEquals((after.pending, after.dropped), (None, Vector.empty))
      assert(after.summary.nonEmpty, after.toString)
    }
  }

  test("Prefix summary: with no summary calls, each turn that leaves the tail leaves with no summary at once") {
    // Finding 10 of the review of 2026-12-09 (summaryCalls 0, the CLI flag --no-memory-calls). The update had a budget
    // of 0 calls, so in each turn the memory said that a summary was not ready, and no summary was on its way.
    val journal = session(30)
    val lm      = summarizer()
    Models.withModel(lm) {
      val store = Counted(SummaryStore.fresh())
      val off   = PrefixSummary.withLeaf(store, () => limit, SummaryCalls.Off)
      val d     = updated(off, journal, off.empty)
      assertEquals(lm.requests.size, 0)
      assertEquals(store.writes.get, 0, "the writes of an update with no calls")
      assertEquals((d.covered, d.pending, d.summary), (first(journal), None, ""))
      val end    = PrefixSummary.span(d.log, 0, d.covered)._2
      val memory = off.project(journal, d, 40_000).memory
      assert(memory.contains(s"The messages 0.0 to 0.${end - 1} left with no summary"), memory)
      assert(!memory.contains("not ready"), memory)
      // The results of an earlier run with calls stay in use.
      val built = updated(strategy(store), journal, strategy().empty)
      assert(built.summary.nonEmpty, built.toString)
      assertEquals(updated(off, journal, off.empty), built)
    }
  }

  /** A case of the law of the room of the field memory: `turns` turns that ended, a summary limit of `chars`
    * characters, and the outcome of each `summarize` call, in the order of the moves. `made(i)` is true when the call
    * `i` makes a summary of `chars` characters, else rule 5 refuses its reply. With `failLast`, the call of the last
    * move fails, so its turns wait for a summary.
    */
  private final case class Notes(turns: Int, chars: Int, made: Vector[Boolean], failLast: Boolean)

  private def notesCases: Gen[Notes] =
    for
      turns <- Gen.choose(40, 70)
      chars <- Gen.choose(100, 1_000)
      made  <- Gen.oneOf(
                // The first call makes a summary, and the tail refuses each later reply.
                Gen.const(Vector.tabulate(turns)(_ == 0)),
                // A summary and a refusal, one after the other, so no two refused moves are adjacent.
                Gen.const(Vector.tabulate(turns)(_ % 2 == 0)),
                Gen.listOfN(turns, Gen.frequency(1 -> true, 3 -> false)).map(_.toVector)
              )
      failLast <- Gen.oneOf(true, false)
    yield Notes(turns, chars, made, failLast)

  /** The ranges of `dropped` with each two adjacent ranges as one range. */
  private def merged(dropped: Vector[(Long, Long)]): Vector[(Long, Long)] =
    dropped.foldLeft(Vector.empty[(Long, Long)]) { (done, range) =>
      done.lastOption match
        case Some((from, until)) if until == range._1 => done.init :+ (from -> range._2)
        case _                                        => done :+ range
    }

  property("Prefix summary: the field memory fits in its room, and adjacent ranges with no summary give one note") {
    // Finding 11 of the review of 2026-12-09. The field memory had one note for each range of `dropped`, with no
    // limit, and the ranges of two adjacent refused moves were two notes. The room of the notes is only
    // PrefixSummary.NotesChars, so after about 24 refused moves the memory took characters that HarnessLimits.tail
    // gives to the tail.
    val Note = """The messages 0\.(\d+) to 0\.(\d+) left with no summary""".r
    val More = """(\d+) more""".r
    forAllNoShrink(notesCases) { c =>
      val next = AtomicInteger(0)
      val lm   = RequestLm { _ =>
        val i = next.getAndIncrement()
        if c.failLast && i >= c.turns - 1 then Left("FAKE-FAILURE")
        else
          val reply = if c.made.lift(i).getOrElse(false) then "S" * c.chars else "y" * (c.chars + 1)
          Right(s"[[ ## summary ## ]]\n$reply\n\n[[ ## completed ## ]]")
      }
      // A tail of one character: each turn leaves the history when the next one ends, so each turn is one move.
      val small   = TailLimit(1, limit.field)
      val s       = PrefixSummary.withLeaf(SummaryStore.fresh(), () => small, own(), summaryChars = c.chars)
      val journal = session(c.turns)
      Models.withModel(lm) {
        val d      = updated(s, journal, s.empty)
        val memory = s.project(journal, d, 40_000).memory
        val ranges = merged(d.dropped)
        assert(
          memory.length <= PrefixSummary.room(c.chars),
          s"the field memory has ${memory.length} characters, and its room is ${PrefixSummary.room(c.chars)}, with " +
            s"${d.dropped.size} ranges with no summary (${ranges.size} after the merge of adjacent ranges)"
        )
        val shown = Note.findAllMatchIn(memory).map(m => m.group(1).toLong -> (m.group(2).toLong + 1)).toVector
        val more  = More.findFirstMatchIn(memory).fold(0)(_.group(1).toInt)
        assertEquals(
          shown.filterNot(ranges.contains),
          Vector.empty,
          s"the notes of ranges that are not merged: $memory"
        )
        assertEquals(shown.size + more, ranges.size, s"the notes and the count of the other ranges: $memory")
      }
    }
  }
