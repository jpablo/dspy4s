package dspy4s.harness

import dspy4s.core.contracts.{DynamicValues, RuntimeContext}
import dspy4s.harness.kernel.*
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import zio.blocks.schema.json.Json
import zio.blocks.schema.{DynamicValue, PrimitiveValue}

import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*

/** The laws of the tail of the memory tree (CODE_HARNESS_DESIGN.md, 7.3, choice 22): the newest turns that ended stay
  * in the history as their full messages while they fit a limit, and only the turns before them are lines of the
  * memory.
  *
  * The live session 3e49e531 of 2026-12-03 gave the choice. A cell printed a list of 104 model IDs in 3,397 characters.
  * The next turn showed that output as one line of 512 bytes, so the model could not answer a question about the list.
  */
class TailLaws extends ScalaCheckSuite:

  private val request = RequestId("FAKE-REQUEST")

  /** A chat turn: the message `message <n>`, a cell with the output `output`, and the reply `reply <n>`. */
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

  /** An output of about `chars` characters with the number of its turn at its start and at its end. */
  private def output(n: Int, chars: Int): String = s"out-start <$n> " + ("x" * chars) + s" out-end <$n>"

  private def logOf(entries: Vector[Entry]): Vector[Logged] =
    Support.logOf(1000L, (Entry.Activated(SessionTree.versions, Support.config(TurnKind.Chat)) +: entries)*)

  /** A chat of `turns` turns that ended. The cell of the turn `n` has the output `out(n)`. */
  private def chat(turns: Int, out: Int => String): Vector[Logged] =
    logOf((0 until turns).toVector.flatMap(n => turn(n, out(n))))

  /** `journal` and the first `k` entries of `extra`, with `seq` after the journal. */
  private def withOpen(journal: Vector[Logged], extra: Vector[Entry], k: Int): Vector[Logged] =
    journal ++ Support.logOf(5000L, extra.take(k)*).map(l => l.copy(seq = l.seq + journal.size))

  /** A summary model: the line is a fixed function of the request. */
  private def summaries(): RequestLm =
    RequestLm(text => Right(s"[[ ## line ## ]]\nS${(text.hashCode & 0x7fffffff) % 100000}\n\n[[ ## completed ## ]]"))

  private def calls(lm: RequestLm, instructions: String): Int =
    lm.requests.asScala.count(_.messages.flatMap(_.text).exists(_.contains(instructions)))

  private def updated(tree: MemoryTree, journal: Vector[Logged], from: MemoryState)(using RuntimeContext): MemoryState =
    tree.update(journal, from).fold(e => fail(e.message), identity)

  /** The strings of a message of the history, as the adapter gives them to the model. */
  private def strings(value: DynamicValue): Vector[String] =
    value match
      case DynamicValue.Primitive(PrimitiveValue.String(s)) => Vector(s)
      case record: DynamicValue.Record                      => DynamicValues.recordEntries(record).flatMap((_, v) => strings(v))
      case sequence: DynamicValue.Sequence                  => sequence.elements.toVector.flatMap(strings)
      case _                                                => Vector.empty

  /** The text of the history of a projection. */
  private def historyOf(p: Projection): String = p.history.messages.flatMap(strings).mkString("\n")

  /** A tree with the tail limit `limit` and no limit of the summaries. */
  private def treeWith(limit: TailLimit, viewChars: Int = MemoryTree.DefaultViewChars): MemoryTree =
    MemoryTree.withLeaves(LineStore.inMemory(), viewChars = viewChars, tail = () => limit)

  // ── The start of the tail (`Tail.start`) ──

  private val sizes: Gen[Vector[Int]] = Gen.listOf(Gen.choose(1, 400)).map(_.toVector)
  private val limits: Gen[TailLimit]  = Gen.choose(0, 2_000).map(TailLimit.ofChars(_, 100))

  /** The characters of the turns of the tail of `turns`. */
  private def tailChars(turns: Vector[Int], limit: TailLimit): Int = turns.drop(Tail.start(turns, limit)).sum

  property("Tail: the turns of the tail take at most the limit") {
    forAll(sizes, limits)((turns, limit) => assert(tailChars(turns, limit) <= limit.chars))
  }

  property("Tail: the start never goes back when a turn ends") {
    forAll(sizes, limits) { (turns, limit) =>
      val starts = (0 to turns.size).map(k => Tail.start(turns.take(k), limit))
      assertEquals(starts, starts.sorted)
      assert(starts.zipWithIndex.forall((start, k) => start >= 0 && start <= k), starts.toString)
    }
  }

  property("Tail: the start stays while the turns of the tail and the new turn fit the limit") {
    forAll(sizes, Gen.choose(1, 400), limits) { (turns, last, limit) =>
      if tailChars(turns, limit) + last <= limit.chars then
        assertEquals(Tail.start(turns :+ last, limit), Tail.start(turns, limit))
    }
  }

  property("Tail: a start that moves leaves at most the target, or only the newest turn") {
    forAll(sizes, Gen.choose(1, 400), limits) { (turns, last, limit) =>
      val (before, after) = (Tail.start(turns, limit), Tail.start(turns :+ last, limit))
      if after > before then
        val all = turns :+ last
        assert(all.drop(after).sum <= limit.target || after == turns.size, s"$after of $all")
        // The move takes the fewest turns out: one more turn in the tail is more than the target.
        assert(all.drop(after - 1).sum > limit.target, s"$after of $all")
    }
  }

  property("Tail: the newest turn stays in the tail when it fits the limit alone") {
    forAll(sizes, Gen.choose(1, 400), limits) { (turns, last, limit) =>
      val start = Tail.start(turns :+ last, limit)
      if last <= limit.chars then assert(start <= turns.size, s"$start") else assertEquals(start, turns.size + 1)
    }
  }

  test("Tail: a limit of no characters has no turn in the tail, and the target is half of the limit") {
    assertEquals(Tail.start(Vector(1, 2, 3), TailLimit.none), 3)
    assertEquals(Tail.start(Vector.empty, TailLimit.ofChars(100, 10)), 0)
    assertEquals(TailLimit.ofChars(101, 10).target, 50)
    // 40 + 40 fit 100. The third turn makes 120, so the oldest turns go out until at most 50 stay.
    assertEquals(Tail.start(Vector(40, 40), TailLimit.ofChars(100, 10)), 0)
    assertEquals(Tail.start(Vector(40, 40, 40), TailLimit.ofChars(100, 10)), 2)
    // The start stays until the limit is full again.
    assertEquals(Tail.start(Vector(40, 40, 40, 40), TailLimit.ofChars(100, 10)), 2)
    assertEquals(Tail.start(Vector(40, 40, 40, 40, 40), TailLimit.ofChars(100, 10)), 4)
  }

  // ── The full messages of a turn that ended (`Window.turnMessages`) ──

  test("Tail: the full messages of a turn start with the history of each step of that turn while it was open") {
    val third = Vector(
      Entry.Input(request, "message <2>", Map.empty, Source.User),
      Entry.TurnStarted,
      Entry.StepStarted(0),
      Entry.Acted("", "look <2>", Some("println(2)")),
      Entry.Observed(output(2, 600), CellOutcome.Ok, Map.empty),
      Entry.Input(request, "more <2>", Map.empty, Source.User),
      Entry.StepStarted(1),
      Entry.Acted("", "look again <2>", Some("println(22)")),
      Entry.Observed(output(22, 600), CellOutcome.Ok, Map.empty),
      Entry.StepStarted(2),
      Entry.Acted("", "reply <2>", None),
      Entry.TurnEnded(TurnOutcome.Replied("reply <2>"))
    )
    val base = chat(2, output(_, 600))
    val full = Window.turnMessages(withOpen(base, third, third.size), 2, 5_000)
    // Three steps acted, and the last one is the reply, so the turn has three messages and no closing message.
    assertEquals(full.size, 3)
    assertEquals(strings(full.last).filter(_ == "reply <2>").size, 1)
    (2 until third.size).foreach { k =>
      val open = Window.openTurn(withOpen(base, third, k), 40_000).history.messages
      assertEquals(full.take(open.size), open, s"after $k entries of the turn")
    }
    val text = full.flatMap(strings).mkString("\n")
    Vector("message <2>", "out-end <2>", "more <2>", "out-end <22>", "println(22)").foreach(part =>
      assert(text.contains(part), s"$part is not in the messages:\n$text")
    )
  }

  test("Tail: the sizes of the turns are the characters of their full messages") {
    val journal = chat(5, n => output(n, 100 * n))
    val turns   = Window.turnSizes(journal, TailLimit.ofChars(0, 5_000))
    assertEquals(turns.size, 5)
    (0 to 5).foreach { from =>
      val whole = turns.drop(from).map(_.at(0)).sum
      assertEquals(Window.turnMessages(journal, from, 5_000).map(Projection.text).sum, whole, s"$from")
    }
    assert(turns.zip(turns.tail).forall((a, b) => a.at(0) < b.at(0)), turns.toString)
    // A field of a message has at most `max` characters and the note of the cut.
    assert(Window.turnSizes(chat(1, output(_, 9_000)), TailLimit.ofChars(0, 500)).head.at(0) < 2_000)
  }

  test("Tail: a turn that ended with no reply has a closing message with its report and its last output") {
    def ended(outcome: TurnOutcome, last: Vector[Entry]): Vector[DynamicValue.Record] =
      val entries = Vector(
        Entry.Input(request, "message <0>", Map.empty, Source.User),
        Entry.TurnStarted,
        Entry.StepStarted(0),
        Entry.Acted("", "look <0>", Some("println(0)")),
        Entry.Observed("FAKE-LAST-OUTPUT", CellOutcome.Ok, Map.empty)
      ) ++ last :+ Entry.TurnEnded(outcome)
      Window.turnMessages(logOf(entries), 0, 5_000)
    val submitted = TurnOutcome.Submitted(Json.String("FAKE-VALUE"))
    Vector(
      submitted           -> Vector.empty,
      TurnOutcome.Aborted -> Vector(Entry.StepStarted(1)),
      TurnOutcome.Aborted -> Vector(
        Entry.Input(request, "late <0>", Map.empty, Source.User),
        Entry.StepStarted(1)
      ),
      TurnOutcome.Failed("FAKE-ERROR") -> Vector(Entry.StepStarted(1))
    ).foreach { (outcome, last) =>
      val messages = ended(outcome, last)
      assertEquals(messages.size, 2, s"$outcome")
      val closing = strings(messages.last)
      assert(closing.exists(_.contains("FAKE-LAST-OUTPUT")), closing.toString)
      assert(closing.contains(outcome.report), closing.toString)
      // The step that heard a message and did not act gives its message to the closing message.
      if last.size == 2 then assert(closing.exists(_.contains("late <0>")), closing.toString)
    }
  }

  test("Tail: a reply that is not the text of the last step has a closing message") {
    val entries = turn(0, "FAKE-OUTPUT").dropRight(1) :+ Entry.TurnEnded(TurnOutcome.Replied("FAKE-OTHER-REPLY"))
    val text    = Window.turnMessages(logOf(entries), 0, 5_000).map(strings)
    assertEquals(text.size, 3)
    assert(text.last.contains("FAKE-OTHER-REPLY"), text.toString)
  }

  test("Tail: a program call has no turn that ended in a chat, so it has no sizes and no messages") {
    val program = Support.logOf(
      1000L,
      (Entry.Activated(SessionTree.versions, Support.config(TurnKind.Program)) +: turn(0, "out").drop(1))*
    )
    assertEquals(Window.turnSizes(program, TailLimit.ofChars(0, 5_000)), Vector.empty)
    assertEquals(Window.turnMessages(program, 0, 5_000), Vector.empty)
  }

  // ── The memory tree with a tail ──

  test("Tail: a long output of the turn before is whole in the next turn, with no summary call (session 3e49e531)") {
    // The list of session 3e49e531 had 104 lines in 3,397 characters. The memory showed its first 512 bytes.
    val list = (1 to 104).map(i => f"fake-provider/fake-model-$i%03d-id").mkString("\n")
    assert(list.length > 3_300, s"${list.length}")
    val journal = withOpen(chat(1, _ => list), turn(1, "short"), 3)
    val lm      = summaries()
    Models.withModel(lm) {
      val tree = treeWith(TailLimit.ofChars(100_000, 5_000))
      val d    = updated(tree, journal, tree.empty)
      val p    = tree.project(journal, d, 40_000)
      assert(historyOf(p).contains(list), historyOf(p))
      assertEquals(p.memory, "")
      assertEquals(lm.requests.size, 0)
      // With no tail, the turn is a part of the memory, and the list is cut.
      val before = MemoryTree.withLeaves(LineStore.inMemory())
      val cut    = before.project(journal, updated(before, journal, before.empty), 40_000)
      assert(!(historyOf(cut) + cut.memory).contains("fake-model-104"), cut.memory)
    }
  }

  test("Tail: while the start stays, a turn adds messages at the end of the history, and the memory stays the same") {
    // The policy prompt has the memory in its system message and then the history, so the provider keeps its cache.
    Models.withModel(summaries()) {
      val limit = TailLimit.ofChars(8_000, 5_000)
      val tree  = treeWith(limit)
      val kept  = (1 to 40).count { n =>
        val base  = chat(n, output(_, 900))
        val state = updated(tree, withOpen(base, turn(n, output(n, 900)), 3), tree.empty)
        // The last call of the turn `n`, and the first call of the turn after it.
        val last  = tree.project(withOpen(base, turn(n, output(n, 900)), 6), state, 40_000)
        val ended = chat(n + 1, output(_, 900))
        val next  = withOpen(ended, turn(n + 1, "short"), 3)
        val first = tree.project(next, updated(tree, next, state), 40_000)
        // The state of the tail holds its start and its cut outputs, so the history changes only when it changes.
        val stays = Tail.fold(Window.turnSizes(base, limit), limit) ==
          Tail.fold(Window.turnSizes(ended, limit), limit)
        if stays then
          assertEquals(first.history.messages.take(last.history.messages.size), last.history.messages, s"turn $n")
          assert(first.history.messages.size > last.history.messages.size, s"turn $n")
          assertEquals(first.memory, last.memory, s"turn $n")
        stays && first.memory.nonEmpty
      }
      assert(kept > 3, s"the start stayed with a memory at only $kept turns")
    }
  }

  test("Tail: each turn that ended is in the memory or in the history, the oldest in the memory") {
    Models.withModel(summaries()) {
      val limit = TailLimit.ofChars(8_000, 5_000)
      val tree  = treeWith(limit)
      (1 to 30).foldLeft(tree.empty) { (state, n) =>
        val journal = withOpen(chat(n, output(_, 900)), turn(n, "short"), 3)
        val d       = updated(tree, journal, state)
        val p       = tree.project(journal, d, 40_000)
        val first   = Tail.fold(Window.turnSizes(journal, limit), limit).first
        (0 until n).foreach { k =>
          val (inMemory, inHistory) = (p.memory.contains(s"message <$k>"), historyOf(p).contains(s"look <$k>"))
          assertEquals(inHistory, k >= first, s"turn $k of $n in the history")
          assertEquals(inMemory, k < first, s"turn $k of $n in the memory")
        }
        assertEquals(p.userRequest, s"message <$n>")
        assert(p.size <= tree.maxSize(40_000), s"${p.size} at turn $n")
        d
      }: Unit
      assertEquals(tree.maxSize(40_000), 40_000 + MemoryTree.room(MemoryTree.DefaultViewChars) + limit.chars)
    }
  }

  test("Tail: a turn of the tail gets no summary call, and a turn that leaves the tail gets its calls") {
    val lm = summaries()
    Models.withModel(lm) {
      val limit = TailLimit.ofChars(8_000, 5_000)
      val tree  = treeWith(limit)
      (1 to 30).foldLeft(tree.empty) { (state, n) =>
        val journal = withOpen(chat(n, output(_, 900)), turn(n, "short"), 3)
        val d       = updated(tree, journal, state)
        // Each turn has one message of more than 512 bytes: its cell.
        assertEquals(
          calls(lm, MemoryTree.compressInstructions),
          Tail.fold(Window.turnSizes(journal, limit), limit).first,
          s"turn $n"
        )
        d
      }: Unit
      assert(calls(lm, MemoryTree.compressInstructions) > 10, "the tail of the law never moved")
    }
  }

  test("Tail: two updates give the same memory and view as one update on the full journal") {
    Models.withModel(summaries()) {
      val tree    = treeWith(TailLimit.ofChars(4_000, 5_000), viewChars = 3_000)
      val journal = withOpen(chat(9, output(_, 700)), turn(9, output(9, 700)), 5)
      val once    = updated(tree, journal, tree.empty)
      assert(once.view.parts.nonEmpty && once.view.upTo < MemoryLog.beforeOpenTurn(journal), once.view.toString)
      (0 to journal.size).foreach { k =>
        val twice = updated(tree, journal, updated(tree, journal.take(k), tree.empty))
        assertEquals(twice, once, s"split after $k entries")
      }
    }
  }

  test("Tail: zoom reads a message of a turn of the tail, and each part of the view") {
    Models.withModel(summaries()) {
      val tree    = treeWith(TailLimit.ofChars(4_000, 5_000))
      val journal = withOpen(chat(9, output(_, 700)), turn(9, "short"), 3)
      val d       = updated(tree, journal, tree.empty)
      assert(d.view.parts.nonEmpty, "the view of the law is empty")
      d.view.parts.foreach(part => assert(tree.zoom(d, part.ref).isRight, part.ref))
      // The cell of the last turn that ended is a message of the log, after the view.
      val cell = d.memory.log.lastIndexWhere(_.kind == MessageKind.Cell)
      assert(cell >= d.view.upTo, s"$cell")
      assert(tree.zoom(d, s"0.$cell").exists(_.contains("out-end <8>")), tree.zoom(d, s"0.$cell").toString)
    }
  }

  test("Tail: after the limit grows, the view stays, and the history starts at the turn after the view") {
    Models.withModel(summaries()) {
      val limit = AtomicReference(TailLimit.ofChars(4_000, 5_000))
      val tree  = MemoryTree.withLeaves(LineStore.inMemory(), tail = () => limit.get)
      val small = withOpen(chat(9, output(_, 700)), turn(9, "short"), 3)
      val d     = updated(tree, small, tree.empty)
      assert(d.view.upTo > 0, "the view of the law is empty")
      limit.set(TailLimit.ofChars(100_000, 5_000))
      val journal = withOpen(chat(10, output(_, 700)), turn(10, "short"), 3)
      val grown   = updated(tree, journal, d)
      assertEquals(grown.view, d.view)
      val p     = tree.project(journal, grown, 40_000)
      val first = grown.memory.log.take(grown.view.upTo.toInt).count(_.kind == MessageKind.Reply)
      (0 until 10).foreach(k => assertEquals(historyOf(p).contains(s"out-end <$k>"), k >= first, s"turn $k"))
    }
  }

  // ── The limit of the tail from the limits of the harness (`HarnessLimits.tail`) ──

  test("Tail: the limits give the tokens that stay after the open turn, the view and the fixed parts") {
    val limits = HarnessLimits()
    assertEquals(limits.contextTokens, 100_000)
    val ratio = HarnessLimits.CharsPerToken
    val rest  = limits.budget + MemoryTree.room(limits.viewChars) + HarnessLimits.FixedChars
    assertEquals(
      limits.tail(None),
      TailLimit((100_000 * ratio - rest) / ratio, limits.budget / 8, TokenMeasure.ratio(ratio.toDouble))
    )
    assert(limits.tail(None).chars > 100_000, limits.tail(None).toString)
    // A window with room for the limit and a reply changes nothing.
    assertEquals(limits.tail(Some(1_000_000L)), limits.tail(None))
    assertEquals(limits.tail(Some(100_000L + HarnessLimits.ReplyTokens)), limits.tail(None))
    // A smaller window gives its tokens, apart from the tokens of a reply.
    val window = 90_000L
    assertEquals(
      limits.tail(Some(window)).tokens,
      ((window - HarnessLimits.ReplyTokens).toInt * ratio - rest) / ratio
    )
    // A window with no room for a tail, and a limit of no tokens, give no tail.
    assertEquals(limits.tail(Some(32_768L)).tokens, 0)
    assertEquals(limits.tail(Some(1L)).tokens, 0)
    assertEquals(limits.copy(contextTokens = 0).tail(None).tokens, 0)
    assertEquals(limits.copy(contextTokens = 0).tail(Some(1_000_000L)).tokens, 0)
  }

  // ── The cut of old outputs in the tail (CODE_HARNESS_CONTEXT.md, 8.4, step 2) ──

  /** A turn of `whole` characters whose outputs save the characters `saves`, in order. */
  private def sized(whole: Int, saves: Vector[Int]): TurnSize = TurnSize(saves.scanLeft(whole)(_ - _))

  private def turnSizes: Gen[Vector[TurnSize]] =
    Gen.listOf(
      for
        whole <- Gen.choose(1, 60)
        saves <- Gen.listOfN(3, Gen.choose(0, 15)).map(_.take(whole / 16).toVector)
      yield sized(whole, saves)
    ).map(_.toVector)

  /** The characters of the tail of `state` for the turns `turns`. */
  private def held(turns: Vector[TurnSize], state: TailStart): Int =
    turns.indices.drop(state.first).map(i => turns(i).at(TailStart.cutOf(turns, state.cut, i))).sum

  property("Tail cut: the start and the cut outputs never go down, and the tail takes at most its limit") {
    forAll(turnSizes, Gen.choose(1, 200)) { (turns, chars) =>
      val limit  = TailLimit.ofChars(chars, 10)
      val states = (0 to turns.size).map(k => Tail.fold(turns.take(k), limit))
      states.zip(states.tail).foreach { (a, b) =>
        assert(a.first <= b.first && a.cut <= b.cut, s"$a then $b")
      }
      assert(held(turns, states.last) <= chars, s"${states.last} for $turns")
    }
  }

  property("Tail cut: the outputs of the two newest turns of the tail keep their full text") {
    forAll(turnSizes, Gen.choose(1, 200)) { (turns, chars) =>
      val state = Tail.fold(turns, TailLimit.ofChars(chars, 10))
      turns.indices.drop(state.first).drop((turns.size - 2 - state.first).max(0)).foreach { i =>
        assertEquals(TailStart.cutOf(turns, state.cut, i), 0, s"turn $i of $turns: $state")
      }
    }
  }

  property("Tail cut: with no output that can take the short form, the start is the start of step 1") {
    forAll(Gen.listOf(Gen.choose(0, 60)).map(_.toVector), Gen.choose(0, 200)) { (sizes, chars) =>
      val limit = TailLimit.ofChars(chars, 10)
      assertEquals(Tail.fold(sizes.map(TurnSize.whole), limit), TailStart(Tail.start(sizes, limit), 0))
    }
  }

  test("Tail cut: the old outputs take the short form before a turn leaves the tail") {
    val limit = TailLimit.ofChars(100, 10)
    val turn  = sized(20, Vector(18))
    assertEquals(Tail.fold(Vector.fill(5)(turn), limit), TailStart(0, 0))
    // Six turns take 120 characters. The cut of the four oldest outputs brings the tail to 48, the target is 50.
    assertEquals(Tail.fold(Vector.fill(6)(turn), limit), TailStart(0, 4))
    // The next turn fits, so the state stays.
    assertEquals(Tail.fold(Vector.fill(7)(turn), limit), TailStart(0, 4))
    // When the cuts are not enough, the oldest turns leave, with their outputs cut.
    assertEquals(Tail.fold(Vector.fill(6)(sized(20, Vector(2))), limit), TailStart(4, 4))
  }

  test("Tail cut: an old long output has a note with its reference, and zoom reads it (session 3e49e531)") {
    val list = (1 to 104).map(i => f"fake-provider/fake-model-$i%03d-id").mkString("\n")
    val lm   = summaries()
    Models.withModel(lm) {
      val field = 5_000
      val long  = Window.turnSizes(chat(1, _ => list), TailLimit.ofChars(0, field)).head.at(0)
      val small = Window.turnSizes(chat(2, n => if n == 0 then list else "short"), TailLimit.ofChars(0, field))(1).at(0)
      // The limit holds the long turn and three short turns, so the fifth short turn passes it.
      val limit   = TailLimit.ofChars(long + 3 * small + small / 2, field)
      val journal = withOpen(chat(5, n => if n == 0 then list else "short"), turn(5, "short"), 3)
      val state   = Tail.fold(Window.turnSizes(journal, TailLimit.ofChars(0, field)), limit)
      assertEquals(state, TailStart(0, 1))
      val tree = treeWith(limit)
      val d    = updated(tree, journal, tree.empty)
      val p    = tree.project(journal, d, 40_000)
      val cell = d.memory.log.indexWhere(_.kind == MessageKind.Cell)
      val note = Window.outputNote(list.length, Some(cell.toLong))
      assert(historyOf(p).contains(note), historyOf(p))
      assert(!historyOf(p).contains("fake-model-050"), historyOf(p))
      // No turn left the tail, so there is no memory and no summary call.
      assertEquals(p.memory, "")
      assertEquals(lm.requests.size, 0)
      assert(tree.zoom(d, s"0.$cell").exists(_.contains("fake-model-050")), tree.zoom(d, s"0.$cell").toString)
    }
  }

  // ── The tail of the window strategy (the choice of 2026-12-08) ──

  test("Window tail: the cell of the turn before is whole in the next turn, and with no tail it is left out") {
    // Session 7a79b11c (2026-12-07): the cell of step 9 of turn 1 did not compile. The window strategy showed turn 1
    // only as the message of the person and the reply, so turn 2 did not see the error.
    val error   = "Line 48: ')' expected, but 'def' found"
    val journal = withOpen(chat(1, _ => error), turn(1, "short"), 3)
    val window  = Window.withTail(() => TailLimit.ofChars(100_000, 5_000))
    val p       = window.project(journal, window.empty, 40_000)
    assert(historyOf(p).contains(error), historyOf(p))
    assert(historyOf(p).contains("look <0>"), historyOf(p))
    assertEquals(p.memory, "")
    assertEquals(window.name, guest.StrategyName.Window)
    val before = Window.project(journal, Window.empty, 40_000)
    assert(!historyOf(before).contains(error), historyOf(before))
    assert(historyOf(before).contains("reply <0>"), historyOf(before))
  }

  test("Window tail: the turns before the tail keep their short form, and the turns of the tail come in full") {
    val field = 5_000
    val big   = Window.turnSizes(chat(1, n => output(n, 3_000)), TailLimit.ofChars(0, field)).head.at(0)
    val limit = TailLimit.ofChars(2 * big + big / 2, field)
    // The open turn has one step that acted, so the history ends with its message.
    val journal = withOpen(chat(4, n => output(n, 3_000)), turn(4, "short"), 5)
    val start   = Tail.fold(Window.turnSizes(journal, TailLimit.ofChars(0, field)), limit)
    assert(start.first >= 1, start.toString)
    val window  = Window.withTail(() => limit)
    val history = historyOf(window.project(journal, window.empty, 40_000))
    // The newest turn that ended is in full, with its whole output.
    assert(history.contains("out-end <3>"), history)
    // The oldest turn left the tail: its reply stays, and its cell is out, with the note that names zoom.
    assert(history.contains("reply <0>"), history)
    assert(!history.contains("out-start <0>"), history)
    assert(history.contains("left out"), history)
    // The messages come oldest first: the short form of turn 0, then the tail, then the open turn.
    assert(history.indexOf("reply <0>") < history.indexOf("out-end <3>"), history)
    assert(history.indexOf("out-end <3>") < history.indexOf("look <4>"), history)
    // The size of a request counts the tail on top of the budget.
    assertEquals(window.maxSize(40_000), 40_000 + limit.chars)
    assertEquals(Window.maxSize(40_000), 40_000)
  }

  test("Window tail: a text with a count takes its tokens at the ratio, so dense old turns leave the window first") {
    // The live check of 2026-12-10 (CODE_HARNESS_CONTEXT.md, 8.5, case 2): old turns of Yi text filled the window part
    // by their characters, and a request had 138,620 tokens for a limit of 100,000.
    val budget                                                = 40_000
    def dense(n: Int, chars: Int, out: String): Vector[Entry] =
      turn(n, out).updated(0, Entry.Input(request, s"message <$n> " + ("y" * chars), Map.empty, Source.User))
    // The cell of the open turn writes a long key, so the status is a piece too.
    val open = dense(8, 1_500, "z" * 1_000)
      .updated(4, Entry.Observed("z" * 1_000, CellOutcome.Ok, Map(("key-" + "k" * 300) -> Json.String("1"))))
    val journal                                    = withOpen(logOf((0 until 8).toVector.flatMap(dense(_, 3_000, "short"))), open, 5)
    def project(measure: TokenMeasure): Projection =
      val window = Window.withTail(() => TailLimit(0, Window.fieldChars(budget), measure))
      window.project(journal, window.empty, budget)
    def turnsIn(p: Projection): Vector[Int] = (0 until 8).toVector.filter(n => historyOf(p).contains(s"reply <$n>"))
    // With no counts, each old turn takes its characters, and the 8 turns fit.
    val plain = project(TokenMeasure.ratio(1.0))
    assertEquals(turnsIn(plain), (0 until 8).toVector)
    // The request after it has a count for each of its texts (`Piece.texts`): 4 tokens for each character.
    val texts = Vector(plain.userRequest, plain.status, plain.observation) ++
      plain.history.messages.flatMap(Projection.texts)
    val counts                        = Piece.keys("fake-dense", texts).map(key => key -> 4L * key.chars).toMap
    val measure                       = TokenMeasure.of("fake-dense", PieceTokens.empty.withNew(counts), 1.0, 1.0)
    def tokens(p: Projection): Double =
      Vector(p.userRequest, p.status, p.observation)
        .map(text => measure.tokens(DynamicValue.Primitive(PrimitiveValue.String(text)))).sum +
        p.history.messages.map(measure.tokens).sum
    val counted = project(measure)
    val kept    = turnsIn(counted)
    // The newest turns stay, and the oldest go first.
    assert(kept.nonEmpty && kept.size < 8, kept.toString)
    assertEquals(kept, (8 - kept.size until 8).toVector)
    // The fields take at most the budget at the ratio, and the short form of one more old turn would pass it.
    assert(tokens(counted) <= budget, s"${tokens(counted)} tokens")
    val older = plain.history.messages(kept.head - 1)
    assert(tokens(counted) + measure.tokens(older) > budget, s"${tokens(counted)} and ${measure.tokens(older)} tokens")
    // The open turn keeps its step, its request and its observation.
    assert(historyOf(counted).contains("look <8>"), historyOf(counted))
    assertEquals(counted.userRequest, plain.userRequest)
    assertEquals(counted.observation, plain.observation)
    // The status, the observation and the request each take their tokens: with a count of half of the budget, fewer
    // old turns fit.
    assert(plain.status.length >= PieceKey.MinChars, plain.status)
    Vector(plain.status, plain.observation, plain.userRequest).foreach { text =>
      val half  = Map(PieceKey.of("fake-dense", text) -> budget / 2L)
      val fewer = turnsIn(project(TokenMeasure.of("fake-dense", PieceTokens.empty.withNew(half), 1.0, 1.0)))
      assert(fewer.nonEmpty && fewer.size < 8, s"${fewer.size} turns for ${text.take(40)}")
    }
  }

  test("Tail room: each strategy keeps the room of its own memory field, and the tail gets the rest") {
    val limits = HarnessLimits()
    val ratio  = HarnessLimits.CharsPerToken
    val chars  = 100_000 * ratio - limits.budget - HarnessLimits.FixedChars
    assertEquals(limits.tail(None, room = 0).tokens, chars / ratio)
    assertEquals(limits.tail(None).tokens, (chars - MemoryTree.room(limits.viewChars)) / ratio)
    // The prefix summary keeps the room of its summary and its notes, not the room of the view of the memory tree.
    val prefix = PrefixSummary.room(PrefixSummary.DefaultSummaryChars)
    assert(prefix < MemoryTree.room(limits.viewChars), prefix.toString)
    assertEquals(limits.tail(None, room = prefix).tokens, (chars - prefix) / ratio)
  }

  test("Harness: the texts of the fields memory and history are true for each context strategy") {
    // Session 7a79b11c: the texts described the memory tree in a window session, so the model looked for lines that
    // the session did not have.
    val memory  = Harness.policyFields("memory")
    val history = Harness.policyFields("history")
    assert(!memory.contains("one line for each part"), memory)
    assert(memory.contains("summary") && memory.contains("lines") && memory.contains("empty"), memory)
    assert(!history.contains("in full, then"), history)
    assert(history.contains("left out"), history)
  }
