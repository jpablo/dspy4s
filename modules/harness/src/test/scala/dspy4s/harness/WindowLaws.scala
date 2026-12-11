package dspy4s.harness

import dspy4s.core.contracts.{DynamicValues, RuntimeContext}
import dspy4s.harness.kernel.*
import dspy4s.harness.kernel.TestStates.*
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAllNoShrink
import zio.blocks.schema.json.Json

import java.util.Locale

import Support.*

/** The laws of the window strategy and of the status section (CODE_HARNESS_DESIGN.md, 7). A step k of the history holds
  * the observation before it, its text and its code. The output of the last cell is the observation of the projection.
  */
class WindowLaws extends ScalaCheckSuite:

  /** The entries of a turn with one step for each output: `text-k`, `code-k` and the output. */
  private def steps(outputs: Vector[String]): Vector[Entry] =
    Vector(
      Entry.Activated(versions, config(steps = 50)),
      Entry.Input(RequestId("task"), "the task", Map.empty, Source.User),
      Entry.TurnStarted
    ) ++ outputs.zipWithIndex.flatMap { (output, k) =>
      Vector(
        Entry.StepStarted(k),
        Entry.Acted("", s"text-$k", Some(s"code-$k")),
        Entry.Observed(output, CellOutcome.Ok, Map.empty)
      )
    } :+ Entry.StepStarted(outputs.size)

  /** The steps that the history holds, by their marker `text-k`. */
  private def stepsIn(p: Projection): Vector[Int] =
    p.history.messages.flatMap(m => "text-(\\d+)".r.findFirstMatchIn(m.toString).map(_.group(1).toInt))

  test("Window: the projection depends on the entries and the time between them, not on the clock time") {
    // The times of the cells and of the turn are differences of times, so a shift of all the times changes nothing.
    val entries = steps(Vector("a", "b", "c"))
    assertEquals(Window.project(logOf(1L, entries*), (), 10_000), Window.project(logOf(999L, entries*), (), 10_000))
  }

  test("Window: the projection, the messages of the memory and the transcript leave out an Overflowed and a Counted") {
    // The live check of 2026-12-09 (gap B, CODE_HARNESS_CONTEXT.md, 8.1, rule 8): the record of an overflow is for a
    // person and for the inspector, and the model does not see it.
    val facts = OverflowFacts(
      "fake-provider/fake-model",
      OverflowLesson.WindowAndRatio(OverflowCounts(90_000L, 95_000L), 380_000L, 90_000L, 4.0),
      OverflowResult.CalledAgain,
      "FAKE-OVERFLOW-TEXT"
    )
    val plain = steps(Vector("a", "b", "c"))
    val noted = plain.flatMap {
      case started: Entry.StepStarted =>
        Vector(started, Entry.Overflowed(facts), Entry.Counted(CountFacts("fake-provider/fake-model", 9L, 8L, 7L)))
      case other => Vector(other)
    }
    val (without, withOverflow) = (logOf(1L, plain*), logOf(1L, noted*))
    assertEquals(Window.project(withOverflow, (), 10_000), Window.project(without, (), 10_000))
    assertEquals(MemoryLog.messages(withOverflow), MemoryLog.messages(without))
    assertEquals(Harness.transcript(withOverflow, 10_000), Harness.transcript(without, 10_000))
  }

  property("Window: the projection fits the budget") {
    forAllNoShrink(Gen.listOf(Gen.choose(0, 5_000).map("x" * _)), Gen.choose(4_000, 20_000)) { (outputs, budget) =>
      val p = Window.project(logOf(1L, steps(outputs.toVector)*), (), budget)
      assert(p.size <= budget, s"${p.size} > $budget")
    }
  }

  test("Window: the last observation is in the projection, cut to at most half of the budget, then its time") {
    // Each entry of `logOf` has the same time, so each cell takes 0.0 s.
    val long = "x" * 10_000
    val p    = Window.project(logOf(1L, steps(Vector("a", long))*), (), 4_000)
    // The cut keeps the start and the end of the output (`Window.outputCut`), in at most half of the budget.
    assert(Window.outputCut(long, 2_000, None).length <= 2_000)
    assertEquals(p.observation, s"${Window.outputCut(long, 2_000, None)}\nThe cell took 0.0 s.")
    val short = Window.project(logOf(1L, steps(Vector("a", "short"))*), (), 4_000)
    assertEquals(short.observation, "short\nThe cell took 0.0 s.")
  }

  test("Window: cut keeps a short text, and cuts a long one with a note of the rest") {
    assertEquals(Window.cut("abc", 10), "abc")
    val cut = Window.cut("x" * 100, 10)
    assert(cut.startsWith("x" * 10) && !cut.startsWith("x" * 11), cut)
    assert(cut.contains("90 more characters"), cut)
  }

  test("Window: the history holds the earlier steps, oldest first, and leaves out the oldest first") {
    val p    = Window.project(logOf(1L, steps(Vector.tabulate(10)(k => s"out-$k-" + "y" * 500))*), (), 3_000)
    val kept = stepsIn(p)
    assert(kept.nonEmpty && kept.size < 10, kept.toString)
    assertEquals(kept, (10 - kept.size until 10).toVector)
  }

  test("Window: the last step stays in the history, also with a long text and a long code") {
    val entries = Vector(
      Entry.Activated(versions, config(steps = 50)),
      Entry.Input(RequestId("task"), "the task", Map.empty, Source.User),
      Entry.TurnStarted,
      Entry.StepStarted(0),
      Entry.Acted("", "text-0 " + "t" * 30_000, Some("c" * 30_000)),
      Entry.Observed("out", CellOutcome.Ok, Map.empty),
      Entry.StepStarted(1)
    )
    Vector(4_000, 40_000).foreach { budget =>
      val p = Window.project(logOf(1L, entries*), (), budget)
      assertEquals(stepsIn(p), Vector(0), s"budget $budget")
      assert(p.size <= budget, s"${p.size} > $budget")
    }
  }

  test("Window: each message of the history has an empty reasoning, so the adapter shows no None for it") {
    val p = Window.project(logOf(1L, steps(Vector("a", "b"))*), (), 10_000)
    assertEquals(p.history.messages.size, 2)
    p.history.messages.foreach { m =>
      assertEquals(DynamicValues.recordGet(m, "reasoning"), Some(DynamicValues.string("")), m.toString)
    }
  }

  test("Window: before the first cell, the observation is empty and the history has no step") {
    val p = Window.project(logOf(1L, steps(Vector.empty)*), (), 4_000)
    assertEquals(p.observation, "")
    assertEquals(p.history.messages, Vector.empty)
  }

  test("Window: update gives no derived data") {
    given RuntimeContext = RuntimeContext()
    assertEquals(Window.update(logOf(1L, steps(Vector("a"))*), ()), Right(()))
  }

  test("Status: the status gives the step, the step limit and the keys of the store") {
    val log = logOf(
      1L,
      Entry.Activated(versions, config(steps = 5)),
      Entry.Input(RequestId("task"), "the task", Map.empty, Source.User),
      Entry.TurnStarted,
      Entry.StepStarted(0),
      Entry.Acted("", "", Some("a")),
      Entry.Observed("", CellOutcome.Ok, Map("b" -> Json.String("1"), "a" -> Json.String("2"))),
      Entry.StepStarted(1),
      Entry.Acted("", "", Some("b")),
      Entry.Observed("", CellOutcome.Ok, Map.empty)
    )
    val status = Status.of(folded(log))
    assertEquals(status, Status(2, 5, Vector("a", "b"), TurnKind.Program))
    assert(status.render.contains("Step 3 of 5"), status.render)
    assert(status.render.contains("a, b"), status.render)
  }

  /** A log with the time of each entry in milliseconds, and `seq` from 0. */
  private def timed(entries: (Long, Entry)*): Vector[Logged] =
    entries.toVector.zipWithIndex.map { case ((at, entry), i) =>
      Logged(i.toLong, Meta(at, Source.Harness, Taint.Trusted, true), entry)
    }

  test(
    "Window: the output of each cell ends with its time, and the status gives the time of the turn and of the last " +
      "call to the model"
  ) {
    // In session 00429ec8 (2026-11-11), the model saw no times, so it gave a false reason for a slow turn. The times
    // come from the journal alone, so the projection stays a pure function of the journal (7).
    val log = timed(
      0L      -> Entry.Activated(versions, config(steps = 5)),
      0L      -> Entry.Input(RequestId("task"), "the task", Map.empty, Source.Harness),
      1_000L  -> Entry.TurnStarted,
      1_000L  -> Entry.StepStarted(0),
      4_000L  -> Entry.Acted("", "text-0", Some("code-0")),
      6_500L  -> Entry.Observed("out-0", CellOutcome.Ok, Map.empty),
      6_500L  -> Entry.StepStarted(1),
      8_500L  -> Entry.Acted("", "text-1", Some("code-1")),
      20_700L -> Entry.Observed("out-1", CellOutcome.Ok, Map.empty),
      20_700L -> Entry.StepStarted(2)
    )
    val p = Window.project(log, (), 40_000)
    assert(p.observation.startsWith("out-1"), p.observation)
    assert(p.observation.endsWith("The cell took 12.2 s."), p.observation)
    // The message of step 1 holds the output of step 0, with its time.
    assert(p.history.messages.exists(_.toString.contains("The cell took 2.5 s.")), p.history.messages.toString)
    // The call to the model of step 1 took 2.0 s, and the turn started 19.7 s before the last entry.
    assert(p.status.contains("The turn has run for 19.7 s, and the last call to the model took 2.0 s."), p.status)
    // Before the first step, the turn has no call to the model, so the status gives no time.
    val first = Window.project(log.take(4), (), 40_000)
    assert(!first.status.contains(" s."), first.status)
  }

  /** A turn of the kind `kind` with two cells and the outputs `first` and `second`. The first cell takes 2.5 s, the
    * call to the model of step 1 takes 2.0 s, and the second cell takes 12.2 s. The last entry comes 19.7 s after the
    * start of the turn.
    */
  private def twoCells(kind: TurnKind, first: String, second: String): Vector[(Long, Entry)] =
    Vector(
      0L      -> Entry.Activated(versions, config(kind, steps = 5)),
      0L      -> Entry.Input(RequestId("task"), "the task", Map.empty, Source.Harness),
      1_000L  -> Entry.TurnStarted,
      1_000L  -> Entry.StepStarted(0),
      4_000L  -> Entry.Acted("", "text-0", Some("code-0")),
      6_500L  -> Entry.Observed(first, CellOutcome.Ok, Map.empty),
      6_500L  -> Entry.StepStarted(1),
      8_500L  -> Entry.Acted("", "text-1", Some("code-1")),
      20_700L -> Entry.Observed(second, CellOutcome.Ok, Map.empty),
      20_700L -> Entry.StepStarted(2)
    )

  /** The times of `twoCells` in the status. */
  private def twoCellsTimes: String = "The turn has run for 19.7 s, and the last call to the model took 2.0 s."

  /** The field `observation` of each message of the history of `p`, oldest first. */
  private def seenIn(p: Projection): Vector[String] =
    p.history.messages.flatMap(m => DynamicValues.recordGet(m, "observation").flatMap(DynamicValues.asString))

  /** The text of a projection: the status, the observation and each message of the history. */
  private def textOf(p: Projection): String =
    (p.status +: p.observation +: p.history.messages.map(_.toString)).mkString("\n")

  // A reply that does not parse is the result of its step, and the next step tells the model what went wrong
  // (CODE_HARNESS_DESIGN.md, 9; the choice of 2026-12-03).

  /** The note that the next step sees after a reply that did not parse, with the error `FAKE-ERROR.` and `start`. */
  private def unparsedNote(start: String): String =
    "Your last reply did not follow the field format, so no cell ran. Write the next reply in the field format.\n" +
      "The parse error: FAKE-ERROR." + (if start.isEmpty then "" else s"\nThe start of the reply: $start")

  /** A turn of the kind `kind` with one cell, and then a reply that did not parse with the start `start`. The call to
    * the model of step 1 takes 2.0 s, and a message comes during that call.
    */
  private def failedStep(kind: TurnKind, start: String, error: String = "FAKE-ERROR."): Vector[(Long, Entry)] =
    twoCells(kind, "out-0", "out-1").take(7) ++ Vector(
      7_000L -> Entry.Input(RequestId("m2"), "FAKE-MESSAGE", Map.empty, Source.Harness),
      8_500L -> Entry.Unparsed(error, start),
      8_500L -> Entry.StepStarted(2)
    )

  test("Window: after a reply that did not parse, the observation is its note with the start and no time note") {
    Vector(TurnKind.Program, TurnKind.Chat).foreach { kind =>
      val p     = Window.project(timed(failedStep(kind, "FAKE-START")*), (), 40_000)
      val heard = if kind == TurnKind.Chat then "\nThe harness wrote: FAKE-MESSAGE" else ""
      assertEquals(p.observation, unparsedNote("FAKE-START") + heard, kind.toString)
      // An empty start, for example of an empty reply, gives no line of the start.
      val empty = Window.project(timed(failedStep(kind, "")*), (), 40_000)
      assertEquals(empty.observation, unparsedNote("") + heard, kind.toString)
      // The last call to the model is the call of the failed step: 2.0 s.
      assert(p.status.endsWith("The turn has run for 7.5 s, and the last call to the model took 2.0 s."), p.status)
    }
  }

  test("Window: after a reply that the provider cut at its token limit, the note and the history name the cut") {
    Vector(TurnKind.Program, TurnKind.Chat).foreach { kind =>
      val p = Window.project(timed(failedStep(kind, "FAKE-START", PolicyAdapter.CutMessage)*), (), 40_000)
      assert(p.observation.startsWith("The provider cut your last reply at its token limit"), p.observation)
      assert(p.observation.contains("Write a shorter reply in the field format"), p.observation)
      assert(p.observation.contains("The start of the reply: FAKE-START"), p.observation)
      assert(!p.observation.contains("did not follow the field format"), p.observation)
      val last = p.history.messages.lastOption.getOrElse(fail("no message"))
      assertEquals(
        DynamicValues.recordGet(last, "text"),
        Some(DynamicValues.string("[The provider cut this reply at its token limit, so no cell ran.]")),
        kind.toString
      )
    }
  }

  test("Window: the history shows a step whose reply did not parse with a fixed text and no code") {
    Vector(TurnKind.Program, TurnKind.Chat).foreach { kind =>
      val p    = Window.project(timed(failedStep(kind, "FAKE-START")*), (), 40_000)
      val last = p.history.messages.lastOption.getOrElse(fail("no message"))
      assertEquals(seenIn(p).lastOption, Some("out-0\nThe cell took 2.5 s."), kind.toString)
      assertEquals(
        DynamicValues.recordGet(last, "text"),
        Some(DynamicValues.string("[This reply did not follow the field format, so no cell ran.]")),
        kind.toString
      )
      assertEquals(DynamicValues.recordGet(last, "code"), None, kind.toString)
      // A later step sees the note as the output of the failed step, as the output of a cell.
      val later = failedStep(kind, "FAKE-START") ++ Vector(
        9_000L  -> Entry.Acted("", "text-2", Some("code-2")),
        10_000L -> Entry.Observed("out-2", CellOutcome.Ok, Map.empty),
        10_000L -> Entry.StepStarted(3)
      )
      val after = Window.project(timed(later*), (), 40_000)
      val heard = if kind == TurnKind.Chat then "\nThe harness wrote: FAKE-MESSAGE" else ""
      assertEquals(seenIn(after).lastOption, Some(unparsedNote("FAKE-START") + heard), kind.toString)
      assertEquals(after.observation, "out-2\nThe cell took 1.0 s.", kind.toString)
    }
  }

  test("Window: a cut output keeps its time note, in the observation and in the message of the history") {
    // The cut keeps the start and the end of an output, and the time note comes after the cut. In a chat, each output
    // has a reference in the memory log, so the note of the cut names zoom.
    val long = "FAKE-START " + "x" * 10_000 + " FAKE-END"
    Vector(TurnKind.Program, TurnKind.Chat).foreach { kind =>
      val p   = Window.project(timed(twoCells(kind, long, long)*), (), 8_000)
      val how = if kind == TurnKind.Chat then "zoom(\"0." else "Print a smaller part of the value"
      Vector(
        (p.observation, "\nThe cell took 12.2 s.", 4_000),
        (seenIn(p).lastOption.getOrElse(fail("no message")), "\nThe cell took 2.5 s.", 1_000)
      ).foreach { (seen, note, max) =>
        assert(seen.endsWith(note), s"$kind: $seen")
        val output = seen.stripSuffix(note)
        assert(output.length <= max, s"$kind: ${output.length} > $max")
        assert(output.startsWith("FAKE-START") && output.endsWith("FAKE-END"), s"$kind: $output")
        assert(output.contains("characters were cut from the middle") && output.contains(how), s"$kind: $output")
      }
    }
  }

  test("Window: a cell with an empty output gives only its time note") {
    val p = Window.project(timed(twoCells(TurnKind.Program, "", "")*), (), 40_000)
    assertEquals(p.observation, "The cell took 12.2 s.")
    assertEquals(seenIn(p).lastOption, Some("The cell took 2.5 s."))
  }

  test("Window: a cell with no Observed, for example after a stop, has no time note") {
    Vector(TurnKind.Program, TurnKind.Chat).foreach { kind =>
      val stopped = twoCells(kind, "out-0", "out-1").take(8) :+ (9_000L -> Entry.StopRequested("FAKE-STOP"))
      val log     = timed(stopped*)
      val text    = textOf(Window.project(log, (), 40_000))
      // Only the cell of step 0 has an `Observed`, so each note in the projection is the note of that cell.
      assertEquals("The cell took [0-9.-]+ s\\.".r.findAllIn(text).toSet, Set("The cell took 2.5 s."), text)
    }
  }

  test("Window: a chat and a program call give the same times in the status and in the outputs") {
    val program = Window.project(timed(twoCells(TurnKind.Program, "out-0", "out-1")*), (), 40_000)
    val chat    = Window.project(timed(twoCells(TurnKind.Chat, "out-0", "out-1")*), (), 40_000)
    assert(program.status.endsWith(twoCellsTimes), program.status)
    assert(chat.status.endsWith(twoCellsTimes), chat.status)
    assertEquals(chat.observation, "out-1\nThe cell took 12.2 s.")
    assertEquals(program.observation, chat.observation)
    assertEquals(seenIn(chat).lastOption, Some("out-0\nThe cell took 2.5 s."))
    assertEquals(seenIn(program).lastOption, seenIn(chat).lastOption)
    // The memory tree projects the open turn with `openTurn`, so it gets the same times.
    assertEquals(Window.openTurn(timed(twoCells(TurnKind.Chat, "out-0", "out-1")*), 40_000).status, chat.status)
  }

  // In a live run of 2026-11-16, the person asked "What happens to the request now?" while a start waited for an
  // approval. The message refused the call, but the model said that the call still waited, and told the person to type
  // /allow, which then said that no call waits.
  test("Window: the first step after a message that refused a waiting call names the call, and a grant gives no note") {
    val rule  = GuardRule("start", ArgMatch.Exact(Json.Object(zio.blocks.chunk.Chunk(("kind", Json.String("Dir"))))))
    val asked = Vector(
      Source.Harness -> Entry.Activated(versions, config(TurnKind.Chat, steps = 5)),
      Source.User    -> Entry.Input(RequestId("m1"), "start it", Map.empty, Source.User),
      Source.Harness -> Entry.TurnStarted,
      Source.Harness -> Entry.StepStarted(0),
      Source.Policy  -> Entry.Acted("", "I start it.", Some("start()")),
      Source.Harness -> Entry.EffectStarted(EffectId(4, 0), "start", Json.Object(zio.blocks.chunk.Chunk.empty)),
      Source.Harness -> Entry.EffectDone(EffectId(4, 0), EffectResult.NeedsApproval(rule)),
      Source.Harness -> Entry.Observed("FAKE-NEEDS-APPROVAL", CellOutcome.Failed("NeedsApproval"), Map.empty),
      Source.Harness -> Entry.StepStarted(1),
      Source.Policy  -> Entry.Acted("", "Type /allow.", None),
      Source.Harness -> Entry.TurnEnded(TurnOutcome.Replied("Type /allow."))
    )
    def logOf(entries: Vector[(Source, Entry)]): Vector[Logged] =
      entries.zipWithIndex.map { case ((source, entry), i) =>
        Logged(i.toLong, Meta(0L, source, Taint.Trusted, true), entry)
      }
    val refused = logOf(
      asked ++ Vector(
        Source.User    -> Entry.Input(RequestId("m2"), "What happens to the request now?", Map.empty, Source.User),
        Source.Harness -> Entry.TurnStarted,
        Source.Harness -> Entry.StepStarted(0)
      )
    )
    val note = Window.project(refused, (), 40_000).observation
    assert(note.contains("refused") && note.contains("start"), note)
    // The memory tree projects the open turn with `openTurn`, so it gets the note too.
    val open = Window.openTurn(refused, 40_000).observation
    assert(open.contains("refused") && open.contains("start"), open)
    // Only the first step of the turn has the note.
    val second = logOf(
      asked ++ Vector(
        Source.User    -> Entry.Input(RequestId("m2"), "What happens to the request now?", Map.empty, Source.User),
        Source.Harness -> Entry.TurnStarted,
        Source.Harness -> Entry.StepStarted(0),
        Source.Policy  -> Entry.Acted("", "I look.", Some("1")),
        Source.Harness -> Entry.Observed("1", CellOutcome.Ok, Map.empty),
        Source.Harness -> Entry.StepStarted(1)
      )
    )
    val later = Window.project(second, (), 40_000)
    assert(!later.observation.contains("refused"), later.observation)
    assert(!later.history.messages.map(_.toString).exists(_.contains("refused")), later.history.toString)
    val granted = logOf(
      asked ++ Vector(
        Source.User    -> Entry.Granted(RequestId("g1"), rule, GrantLifetime.Once),
        Source.User    -> Entry.Input(RequestId("g1"), "The person approved a call of `start`.", Map.empty, Source.User),
        Source.Harness -> Entry.TurnStarted,
        Source.Harness -> Entry.StepStarted(0)
      )
    )
    val after = Window.project(granted, (), 40_000).observation
    assert(!after.contains("refused"), after)
  }

  test("Window: in a chat, the time note comes right after the output, before the messages that came during the cell") {
    val log = timed(
      0L     -> Entry.Activated(versions, config(TurnKind.Chat, steps = 5)),
      0L     -> Entry.Input(RequestId("m1"), "FAKE-QUESTION", Map.empty, Source.Harness),
      1_000L -> Entry.TurnStarted,
      1_000L -> Entry.StepStarted(0),
      4_000L -> Entry.Acted("", "text-0", Some("code-0")),
      5_000L -> Entry.Input(RequestId("m2"), "FAKE-MESSAGE", Map.empty, Source.Harness),
      6_500L -> Entry.Observed("out-0", CellOutcome.Ok, Map.empty),
      6_500L -> Entry.StepStarted(1)
    )
    val p = Window.project(log, (), 40_000)
    assertEquals(p.observation, "out-0\nThe cell took 2.5 s.\nThe harness wrote: FAKE-MESSAGE")
  }

  test("Status: in a chat, the times are of the open turn, and a new turn has no time before its first call") {
    val ended = twoCells(TurnKind.Chat, "out-0", "out-1") ++ Vector(
      21_000L -> Entry.Acted("", "FAKE-REPLY", None),
      21_000L -> Entry.TurnEnded(TurnOutcome.Replied("FAKE-REPLY")),
      30_000L -> Entry.Input(RequestId("m2"), "FAKE-SECOND", Map.empty, Source.Harness),
      30_000L -> Entry.TurnStarted,
      30_000L -> Entry.StepStarted(0)
    )
    val before = Window.project(timed(ended*), (), 40_000).status
    assert(!before.contains(" s."), before)
    val acted = ended ++ Vector(
      33_000L -> Entry.Acted("", "text-2", Some("code-2")),
      34_000L -> Entry.Observed("out-2", CellOutcome.Ok, Map.empty),
      34_000L -> Entry.StepStarted(1)
    )
    val after = Window.project(timed(acted*), (), 40_000).status
    assert(after.endsWith("The turn has run for 4.0 s, and the last call to the model took 3.0 s."), after)
  }

  test("Status: the times have one decimal and a dot, also in a locale with a decimal comma") {
    val original = Locale.getDefault
    Locale.setDefault(Locale.GERMANY)
    try
      val p = Window.project(timed(twoCells(TurnKind.Program, "out-0", "out-1")*), (), 40_000)
      assert(p.observation.endsWith("The cell took 12.2 s."), p.observation)
      assert(p.status.endsWith(twoCellsTimes), p.status)
    finally Locale.setDefault(original)
  }

  test("Status: a negative time, for example after a change of the clock, is 0.0 s") {
    assertEquals(Window.cellNote(-1_000L), "The cell took 0.0 s.")
    assertEquals(
      TurnTimes(-1_000L, -1L).render,
      "The turn has run for 0.0 s, and the last call to the model took 0.0 s."
    )
  }

  /** The status text before the step `step` of a turn of the kind `kind` with the step limit 10. */
  private def statusAt(kind: TurnKind, step: Int): String =
    val base = SessionState.initial
    Status.of(base.edit(
      config = base.config.copy(kind = kind, steps = 10),
      closed = false,
      position = Position.BeforeStep(step)
    )).render

  test("Status: in a chat, the last step that can run a cell says that the next step only answers") {
    // In a live session of 2026-11-10, "Step 10 of 10" made the model answer one step early, with no code.
    val last = statusAt(TurnKind.Chat, 9)
    assert(last.contains("Step 10 of 10"), last)
    assert(last.contains("The next step only answers, with no code."), last)
    val earlier = statusAt(TurnKind.Chat, 5)
    assert(!earlier.contains("The next step only answers"), earlier)
    assert(statusAt(TurnKind.Chat, 10).contains("answer with no code"), statusAt(TurnKind.Chat, 10))
    // A program call has no step that only answers, so its last step has no such text.
    val program = statusAt(TurnKind.Program, 9)
    assert(!program.contains("The next step only answers"), program)
  }

  // ── The history and the limit of a cell output (the review of 2026-12-09, finding 2) ──

  // The limit of a cell output became 16,000 characters (the choice of 2026-12-08). But the history cut the output of a
  // cell and the messages after it as one text, to an eighth of the budget (5,000 characters with the defaults). So a
  // later step lost the end of the output and each message that its step heard after the cell, also in the tail.

  /** The message that step 1 hears after the cell of step 0: the report of a job, from the harness. */
  test(
    "Window: the sizes of the window, of a turn text and of a manual piece come from the budget and the output limit"
  ) {
    // The relations that the doc of HarnessLimits writes (the review of 2026-12-09, finding 2).
    val limits = HarnessLimits()
    assert(limits.maxObservation <= limits.budget / 2, "with the default limits, the next step sees a whole output")
    assertEquals(Window.fieldChars(limits.budget), limits.budget / 8)
    assertEquals(limits.tail(None, 0).field, Window.fieldChars(limits.budget))
    assertEquals(HarnessManual.pieceChars(limits.maxObservation), limits.maxObservation - HarnessManual.NotesRoom)
    // The facts of an activation hold the tokens of a request, so the activation reads the tail of the session.
    val facts =
      limits.copy(contextTokens = 7).facts(None, sandbox.HostList.empty, java.nio.file.Path.of("/fake-home"), Set.empty)
    assertEquals(facts.limits.contextTokens, Some(7))
    Vector(limits, HarnessLimits(budget = 8_000, maxObservation = 30_000), HarnessLimits(maxObservation = Int.MaxValue))
      .foreach { l =>
        assert(l.turnTextChars >= l.budget, l.toString)
        assert(l.turnTextChars >= (2L * l.maxObservation).min(Int.MaxValue.toLong), l.toString)
      }
  }

  private def jobReport: String = "FAKE-JOB-REPORT: the job j1 ended."

  /** A chat turn: a message of the person, the cell of step 0 with `output`, the message `jobReport` after that cell,
    * and the steps 1 and 2 with short outputs. The last entry is the start of step 3. With `ended`, step 3 replies, the
    * turn ends, and the person starts a new turn.
    */
  private def heardAfter(output: String, ended: Boolean): Vector[Logged] =
    val open = Vector(
      Entry.Activated(versions, config(TurnKind.Chat, steps = 10)),
      Entry.Input(RequestId("m1"), "FAKE-QUESTION", Map.empty, Source.User),
      Entry.TurnStarted,
      Entry.StepStarted(0),
      Entry.Acted("", "text-0", Some("code-0")),
      Entry.Observed(output, CellOutcome.Ok, Map.empty),
      Entry.Input(RequestId("job"), jobReport, Map.empty, Source.Harness),
      Entry.StepStarted(1),
      Entry.Acted("", "text-1", Some("code-1")),
      Entry.Observed("out-1", CellOutcome.Ok, Map.empty),
      Entry.StepStarted(2),
      Entry.Acted("", "text-2", Some("code-2")),
      Entry.Observed("out-2", CellOutcome.Ok, Map.empty),
      Entry.StepStarted(3)
    )
    val next = Vector(
      Entry.Acted("", "FAKE-REPLY", None),
      Entry.TurnEnded(TurnOutcome.Replied("FAKE-REPLY")),
      Entry.Input(RequestId("m2"), "FAKE-SECOND", Map.empty, Source.User),
      Entry.TurnStarted,
      Entry.StepStarted(0)
    )
    logOf(1L, (if ended then open ++ next else open)*)

  /** Checks that one message of the history of `p` holds the start of the long output, the end of that output, and the
    * message `jobReport` that its step heard after the cell. `where` names the projection in a failure.
    */
  private def keepsHeard(p: Projection, where: String): Unit =
    val seen = seenIn(p).find(_.contains("FAKE-OUT-START")).getOrElse(
      fail(s"$where: no message of the history holds the long output")
    )
    assert(
      seen.contains(s"The harness wrote: $jobReport"),
      s"$where: the message of step 1 lost the message that its step heard after the cell. It ends with:\n" +
        seen.takeRight(200)
    )
    assert(
      seen.contains("FAKE-OUT-END"),
      s"$where: the message of step 1 lost the end of the output. It ends with:\n${seen.takeRight(200)}"
    )

  /** An output of 15,000 characters: within the default limit of a cell output, so the effects keep it whole. */
  private def longOutput: String = "FAKE-OUT-START " + "x" * 15_000 + " FAKE-OUT-END"

  test(
    "Window: with the default limits, two steps later the history keeps a message heard after a long output, and " +
      "the end of the output"
  ) {
    val limits = HarnessLimits()
    assert(longOutput.length <= limits.maxObservation, longOutput.length.toString)
    val open = heardAfter(longOutput, ended = false)
    // Step 1 sees the whole output and the report.
    val now = Window.project(open.take(8), (), limits.budget).observation
    assert(now.contains("FAKE-OUT-END") && now.contains(jobReport), now.takeRight(200))
    keepsHeard(Window.project(open, (), limits.budget), "project, two steps later")
    keepsHeard(Window.openTurn(open, limits.budget), "openTurn, two steps later")
  }

  test(
    "Window: with the default limits, the tail of the next turn keeps a message heard after a long output, and the " +
      "end of the output"
  ) {
    val limits = HarnessLimits()
    val tail   = Window.withTail(() => limits.tail(None, 0))
    keepsHeard(tail.project(heardAfter(longOutput, ended = true), tail.empty, limits.budget), "the tail")
  }

  property(
    "Window: for each budget and output limit, the history and the tail keep a message heard after an output, and " +
      "the end of the output, and the projection fits"
  ) {
    forAllNoShrink(Gen.choose(8_000, 80_000), Gen.choose(1_000, 20_000)) { (budget, maxObservation) =>
      val limits = HarnessLimits(budget = budget, maxObservation = maxObservation)
      // The output of a long cell, as the effects keep it: its start and its end, within the limit of a cell output.
      val long   = "FAKE-OUT-START " + "x" * (2 * maxObservation) + " FAKE-OUT-END"
      val output = Window.cellPreview(long, maxObservation, 1L, Vector.empty)
      val where  = s"budget $budget, output limit $maxObservation"
      val p      = Window.project(heardAfter(output, ended = false), (), budget)
      assert(p.size <= budget, s"$where: the projection has ${p.size} characters")
      keepsHeard(p, s"project, $where")
      val tail = Window.withTail(() => limits.tail(None, 0))
      val next = tail.project(heardAfter(output, ended = true), tail.empty, budget)
      assert(next.size <= tail.maxSize(budget), s"$where: the projection with the tail has ${next.size} characters")
      keepsHeard(next, s"the tail, $where")
    }
  }
