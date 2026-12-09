package dspy4s.harness

import dspy4s.core.contracts.{DynamicValues, RuntimeContext}
import dspy4s.harness.kernel.*
import munit.FunSuite
import zio.blocks.schema.{DynamicValue, PrimitiveValue}

import scala.jdk.CollectionConverters.*

/** The laws of the prefix summary (CODE_HARNESS_CONTEXT.md, 8.1, rules 4 and 5, and 8.4, step 3): the newest turns stay
  * in full, and one summary takes the place of the turns that leave the tail.
  */
class PrefixSummaryLaws extends FunSuite:

  private val request = RequestId("FAKE-REQUEST")

  private def turn(n: Int, output: String): Vector[Entry] =
    Vector(
      Entry.Input(request, s"message <$n>", Map.empty, Source.User),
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

  private def strategy(store: SummaryStore = SummaryStore.inMemory(), chars: Int = 12_000): PrefixSummary =
    PrefixSummary.withLeaf(store, () => limit, summaryChars = chars)

  private def updated(s: PrefixSummary, journal: Vector[Logged], from: PrefixState)(using RuntimeContext): PrefixState =
    s.update(journal, from).fold(e => fail(e.message), identity)

  /** The states of the turns 1 to `turns`, each after the update of its journal. */
  private def run(s: PrefixSummary, turns: Int)(using RuntimeContext): Vector[(Vector[Logged], PrefixState)] =
    (1 to turns).foldLeft(Vector.empty[(Vector[Logged], PrefixState)]) { (done, n) =>
      val journal = session(n)
      done :+ (journal -> updated(s, journal, done.lastOption.fold(s.empty)(_._2)))
    }

  private def first(journal: Vector[Logged]): Int = Tail.fold(Window.turnSizes(journal, limit.field), limit).first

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

  test("Prefix summary: a failed call drops the turns with a note, and the next move tries again") {
    val fails = RequestLm(_ => Left("the provider failed"))
    Models.withModel(fails) {
      val (_, d) = run(strategy(), 30).last
      assertEquals(d.summary, "")
      assert(d.dropped.size >= 2, d.dropped.toString)
      assert(fails.requests.size >= 2)
    }
  }

  test("Prefix summary: the store keeps each summary, so the same journal again makes no call") {
    val lm    = summarizer()
    val store = SummaryStore.inMemory()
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
