package dspy4s.harness.cli

import dspy4s.harness.Draft
import dspy4s.harness.guest.{Mode, Scope}
import dspy4s.harness.host.{Activity, MemoryUse, WorkRuntime}
import dspy4s.harness.kernel.*
import dspy4s.harness.kernel.TestStates.*
import zio.blocks.chunk.Chunk
import zio.blocks.schema.json.Json

/** The laws of the screen model of the line editor (CLI_SCREEN.md): the rows of the history, the live block, the footer
  * and `/show`.
  */
class ScreenLaws extends munit.FunSuite:

  private val look = Look(Detail.Compact, ReasoningView.Line, Glyphs.unicode)

  // The draft of a step (CLI_SCREEN.md, 13).
  private val thought = "the first line of a fake thought\nthe second line\nthe third line\nthe fourth line"
  private val drafted = Draft(thought, "[[ ## text ## ]]\nI'll read the file.\n\n[[ ## code ## ]]\nread(\"a\")")

  private def at(seq: Long, millis: Long, entry: Entry, source: Source = Source.Harness): Logged =
    Logged(seq, Meta(millis, source, Taint.Trusted, true), entry)

  private def call(cell: Long, n: Int, op: String, fields: (String, Json)*): Entry =
    Entry.EffectStarted(EffectId(cell, n), op, Json.Object(Chunk(fields*)))

  private def done(cell: Long, n: Int, rendered: String): Entry =
    Entry.EffectDone(EffectId(cell, n), EffectResult.Value(Json.String(rendered), rendered))

  private def text(s: String): Json = Json.String(s)

  /** The rows that the entries of `log` print, as plain text. */
  private def printed(log: Vector[Logged], with_ : Look = look): Vector[String] =
    log.foldLeft((Screen.empty, Vector.empty[String])) { case ((screen, out), logged) =>
      val (next, rows) = Screen.after(screen, logged, with_)
      (next, out ++ rows.map(_.plain))
    }._2

  /** The screen after the entries of `log`. */
  private def screenOf(log: Vector[Logged], with_ : Look = look): Screen =
    log.foldLeft(Screen.empty)((screen, logged) => Screen.after(screen, logged, with_)._1)

  private val state: SessionState =
    val base = SessionState.initial
    base.edit(config = base.config.copy(steps = 10, scope = Scope.Directory("/home/a/code/shop")))

  // A turn of two steps: a cell with a failed test command, then the reply.
  private val turn = Vector(
    at(1, 1_000, Entry.TurnStarted),
    at(2, 1_100, Entry.StepStarted(0)),
    at(
      3,
      2_000,
      Entry.Acted("Run the tests.", "I'll run the tests of the cart first.", Some("exec(\"sbt cart/test\")"))
    ),
    at(4, 2_100, call(3, 0, "exec", "command" -> text("sbt cart/test"))),
    at(5, 6_300, done(3, 0, "[error] Failed: Total 14, Failed 2\n[exit code 1]")),
    at(6, 6_400, Entry.Observed("res0: String = ...", CellOutcome.Ok, Map.empty)),
    at(7, 6_500, Entry.StepStarted(1)),
    at(8, 13_000, Entry.Acted("", "Two tests fail on the rounding.\nThe total rounds each line.", None)),
    at(9, 13_100, Entry.TurnEnded(TurnOutcome.Replied("Two tests fail on the rounding.\nThe total rounds each line.")))
  )

  // ── The history ──

  test("Screen: a finished step prints its reasoning line, its text and the summary of its cell") {
    assertEquals(
      printed(turn.take(6)),
      Vector(
        "  ▸ Reasoning · 14 characters",
        "  I'll run the tests of the cart first.",
        "  ▸ Ran 1 command · exit 1 · 4.4 s  #3"
      )
    )
  }

  test("Screen: the first model text after a user message has a blank row in the live block and in the history") {
    val input = at(0, 900, Entry.Input(RequestId("r1"), "Why do the tests fail?", Map.empty, Source.User), Source.User)
    val log   = input +: turn
    val quiet = look.copy(reasoning = ReasoningView.Off)
    val live  = Screen.live(screenOf(log.take(3)), state, 1_200, quiet, None, Some(drafted))
    assertEquals(
      (live.rows.map(_.plain).take(2), printed(log.take(7), quiet)),
      (
        Vector("", "  I'll read the file."),
        Vector("", "  I'll run the tests of the cart first.", "  ▸ Ran 1 command · exit 1 · 4.4 s  #3")
      )
    )
  }

  test("Screen: the reply prints in full after a blank row, and the end of the turn prints one line") {
    assertEquals(
      printed(turn).drop(3),
      Vector(
        "",
        "● Two tests fail on the rounding.",
        "  The total rounds each line.",
        "",
        "  Done · 2 steps · 1 cell · 12 s"
      )
    )
  }

  test("Screen: the summary of a cell names what its calls did, in the order of the calls") {
    val calls = Vector(
      call(3, 0, "read", "path"               -> text("a.txt")),
      call(3, 1, "read", "path"               -> text("b.txt")),
      call(3, 2, "exec", "command"            -> text("ls")),
      call(3, 3, "edit", "path"               -> text("a.txt"), "old"       -> text("x"), "new" -> text("y")),
      call(3, 4, "write", "path"              -> text("c.txt"), "content"   -> text("z")),
      call(3, 5, "spawn", "command"           -> text("sleep 30"), "report" -> Json.Boolean(true)),
      call(3, 6, "llmQueryBatched", "prompts" -> Json.Array(Chunk(text("a"), text("b")))),
      call(3, 7, "store", "key"               -> text("plan"), "value"      -> text("x")),
      call(3, 8, "zoom", "ref"                -> text("3.5"))
    )
    val log =
      Vector(at(1, 0, Entry.TurnStarted), at(2, 0, Entry.StepStarted(0)), at(3, 0, Entry.Acted("", "", Some("x")))) ++
        calls.zipWithIndex.flatMap((c, i) => Vector(at(4L + 2 * i, 0, c), at(5L + 2 * i, 0, done(3, i, "ok")))) :+
        at(30, 1_000, Entry.Observed("", CellOutcome.Ok, Map.empty))
    assertEquals(
      printed(log).last,
      "  ▸ Read 2 files, ran 1 command, edited 1 file, wrote 1 file, started job 3.5, asked the model 2 questions, " +
        "wrote the store, read the memory · 1.0 s  #3"
    )
  }

  // A reply that does not parse is a step of its own, and the next step tells the model (CODE_HARNESS_DESIGN.md, 9;
  // CLI_SCREEN.md, 3).
  private def failedReply: Vector[Logged] =
    Vector(
      at(1, 1_000, Entry.TurnStarted),
      at(2, 1_100, Entry.StepStarted(0)),
      at(3, 2_000, Entry.Unparsed("Missing required output field: text\nFAKE-DETAIL", "Here are two cells.\n```scala")),
      at(4, 2_100, Entry.StepStarted(1)),
      at(5, 3_000, Entry.Acted("", "Done.", None)),
      at(6, 3_100, Entry.TurnEnded(TurnOutcome.Replied("Done.")))
    )

  test("Screen: a reply that did not parse prints one line with the first line of the parse error") {
    val line = "  ✗ The reply did not follow the field format · Missing required output field: text"
    assertEquals(printed(failedReply.take(3)), Vector(line))
    // The failed step counts as a step with no cell, and the live block shows no row of it.
    assertEquals(printed(failedReply).last, "  Done · 2 steps · 0 cells · 2.1 s")
    val live = Screen.live(screenOf(failedReply.take(3)), state, 2_500, look, None)
    assertEquals(live.rows.size, 1, live.rows.map(_.plain).toString)
    // A long first line is cut.
    val start = Vector(at(1, 0, Entry.TurnStarted), at(2, 0, Entry.StepStarted(0)))
    val long  = printed(start :+ at(3, 0, Entry.Unparsed("e" * 200, "")))
    assertEquals(long, Vector(s"  ✗ The reply did not follow the field format · ${"e" * 80}…"))
  }

  test("Screen: the full detail of a reply that did not parse also shows the start of the reply") {
    assertEquals(
      printed(failedReply.take(3), look.copy(detail = Detail.Full)),
      Vector(
        "  ✗ The reply did not follow the field format · Missing required output field: text",
        "    Here are two cells.",
        "    ```scala"
      )
    )
  }

  test("Screen: a cell with no call, and each cell that failed, has its own summary") {
    def ended(outcome: CellOutcome, output: String = ""): String =
      printed(Vector(
        at(1, 0, Entry.TurnStarted),
        at(2, 0, Entry.StepStarted(0)),
        at(3, 0, Entry.Acted("", "", Some("x"))),
        at(4, 60_000, Entry.Observed(output, outcome, Map.empty))
      )).last
    assertEquals(ended(CellOutcome.Ok, "a\nb\nc"), "  ▸ Ran a cell · 3 lines of output · 1 m 0 s  #3")
    assertEquals(ended(CellOutcome.CompileError(Vector("e1", "e2"))), "  ✗ The cell did not compile · 2 errors  #3")
    assertEquals(
      ended(CellOutcome.Failed("java.io.IOException: gone\n\tat x")),
      "  ✗ The cell failed: java.io.IOException: gone  #3"
    )
    assertEquals(ended(CellOutcome.TimedOut(60_000)), "  ✗ The cell stopped at its time limit · 60 s  #3")
  }

  // In a live run of 2026-11-19, one type error of 17 lines showed as "17 errors". The REPL keeps each line of the
  // text of the compiler, and the last line of that text says "1 error found".
  test("Screen: a compile error counts the errors of the compiler, and not the lines of its text or the hint") {
    def ended(outcome: CellOutcome): String =
      printed(Vector(
        at(1, 0, Entry.TurnStarted),
        at(2, 0, Entry.StepStarted(0)),
        at(3, 0, Entry.Acted("", "", Some("x"))),
        at(4, 1_000, Entry.Observed("", outcome, Map.empty))
      )).last
    val error = Vector(
      "-- [E007] Type Mismatch Error: -------------------------------------------------",
      "1 |sessions().groupBy(_.status).foreach { case (status, cards) => println(cards.size) }",
      "  |Found:    (x$1: (String, Vector[SessionCard]))",
      "  |Required: ((String, Vector[SessionCard])) => Unit"
    )
    val hint = "Hint: Use one name for the pair."
    assertEquals(
      ended(CellOutcome.CompileError(error ++ Vector("1 error found", hint))),
      "  ✗ The cell did not compile · 1 error  #3"
    )
    assertEquals(
      ended(CellOutcome.CompileError(error ++ error ++ Vector("2 errors found", hint))),
      "  ✗ The cell did not compile · 2 errors  #3"
    )
    // The parser gives one element for each error, and no line with the count.
    assertEquals(
      ended(CellOutcome.CompileError(Vector("Line 1: e1", "Line 2: e2", hint))),
      "  ✗ The cell did not compile · 2 errors  #3"
    )
  }

  // In a live run of 2026-11-19, the call of sessions() showed as "sessions null", and the calls tell, start and
  // observe showed their arguments as raw JSON.
  test("Screen: the calls of Sessions have words, and a call with no arguments shows no null") {
    val calls = Vector(
      Entry.EffectStarted(EffectId(3, 0), "sessions", Json.Null),
      call(3, 1, "tell", "session"    -> text("s-1"), "message"      -> text("go on")),
      call(3, 2, "start", "goal"      -> text("Write a.txt"), "kind" -> text("Scratch"), "strategy" -> text("Window")),
      call(3, 3, "observe", "session" -> text("s-1"), "question"     -> text("why?")),
      Entry.EffectStarted(EffectId(3, 4), "now", Json.Null)
    )
    val log =
      Vector(at(1, 0, Entry.TurnStarted), at(2, 0, Entry.StepStarted(0)), at(3, 0, Entry.Acted("", "", Some("x")))) ++
        calls.zipWithIndex.flatMap((c, i) => Vector(at(4L + 2 * i, 0, c), at(5L + 2 * i, 0, done(3, i, "ok")))) :+
        at(30, 1_000, Entry.Observed("", CellOutcome.Ok, Map.empty))
    val rows = printed(log, look.copy(detail = Detail.Full))
    Vector(
      "    ✓ list the sessions ·",
      "    ✓ tell s-1: go on ·",
      "    ✓ start a session: Write a.txt ·",
      "    ✓ observe s-1: why? ·",
      "    ✓ now ·"
    ).foreach(start => assert(rows.exists(_.startsWith(start)), s"no row [$start] in\n${rows.mkString("\n")}"))
    assert(!rows.exists(_.contains("null")), rows.mkString("\n"))
    assertEquals(
      printed(log).last,
      "  ▸ Listed the sessions, sent 1 message, started 1 session, ran 1 probe, called now · 1.0 s  #3"
    )
  }

  // The bounded calls of a large file (2026-12-06): a loop of readLines over one file reads one file.
  test("Screen: the calls of a large file name the path, the lines and the pattern, and count each file once") {
    // A grep of the whole file has to Long.MaxValue (2026-12-07), and only a narrower grep names its lines.
    def grep(cell: Long, n: Int, from: Long, to: Long): Entry =
      val fields = Vector("path" -> text("app.log"), "pattern" -> text("WARN"), "max" -> Json.Number(100))
      call(cell, n, "grep", (fields ++ Vector("from" -> Json.Number(from), "to" -> Json.Number(to)))*)
    val calls = Vector(
      call(3, 0, "fileSize", "path"  -> text("app.log")),
      call(3, 1, "readLines", "path" -> text("app.log"), "from"    -> Json.Number(1), "count"    -> Json.Number(1000)),
      call(3, 2, "readLines", "path" -> text("app.log"), "from"    -> Json.Number(1001), "count" -> Json.Number(1000)),
      call(3, 3, "grep", "path"      -> text("app.log"), "pattern" -> text("ERROR"), "max"       -> Json.Number(20)),
      grep(3, 4, 1, Long.MaxValue),
      grep(3, 5, 4800, 4999),
      grep(3, 6, 4800, Long.MaxValue)
    )
    val log =
      Vector(at(1, 0, Entry.TurnStarted), at(2, 0, Entry.StepStarted(0)), at(3, 0, Entry.Acted("", "", Some("x")))) ++
        calls.zipWithIndex.flatMap((c, i) => Vector(at(4L + 2 * i, 0, c), at(5L + 2 * i, 0, done(3, i, "ok")))) :+
        at(30, 1_000, Entry.Observed("", CellOutcome.Ok, Map.empty))
    assertEquals(printed(log).last, "  ▸ Read 1 file, searched 1 file · 1.0 s  #3")
    val rows = printed(log, look.copy(detail = Detail.Full))
    Vector(
      "    ✓ size of app.log ·",
      "    ✓ read app.log lines 1-1000 ·",
      "    ✓ read app.log lines 1001-2000 ·",
      "    ✓ grep ERROR in app.log ·",
      "    ✓ grep WARN in app.log ·",
      "    ✓ grep WARN in app.log lines 4800-4999 ·",
      "    ✓ grep WARN in app.log from line 4800 ·"
    ).foreach(start => assert(rows.exists(_.startsWith(start)), s"no row [$start] in\n${rows.mkString("\n")}"))
  }

  // In the live session of 2026-11-15, the controller zoomed into a work session, and the screen showed "zoom 40". The
  // line did not show which session the controller read.
  test("Screen: a zoom into another session names that session, and a zoom of this session shows only the reference") {
    val calls = Vector(
      call(3, 0, "zoom", "ref"     -> text("3.5")),
      call(3, 1, "zoom", "session" -> text("s-1"), "ref" -> text("0.0"))
    )
    val log =
      Vector(at(1, 0, Entry.TurnStarted), at(2, 0, Entry.StepStarted(0)), at(3, 0, Entry.Acted("", "", Some("x")))) ++
        calls.zipWithIndex.flatMap((c, i) => Vector(at(4L + 2 * i, 0, c), at(5L + 2 * i, 0, done(3, i, "ok")))) :+
        at(30, 1_000, Entry.Observed("", CellOutcome.Ok, Map.empty))
    val rows = printed(log, look.copy(detail = Detail.Full))
    Vector("    ✓ zoom 3.5 ·", "    ✓ zoom s-1: 0.0 ·")
      .foreach(start => assert(rows.exists(_.startsWith(start)), s"no row [$start] in\n${rows.mkString("\n")}"))
  }

  test("Screen: with the full detail, a finished cell prints its code, each call with its result, and its output") {
    val rows = printed(turn.take(6), look.copy(detail = Detail.Full)).drop(2)
    assertEquals(
      rows,
      Vector(
        "  ▾ Ran 1 command · exit 1 · 4.4 s  #3",
        "    │ exec(\"sbt cart/test\")",
        "    ✗ $ sbt cart/test · exit 1 · 4.2 s  #3.0",
        "      [error] Failed: Total 14, Failed 2",
        "      [exit code 1]",
        "    ✓ The cell ended · 1 line of output",
        "      res0: String = ..."
      )
    )
  }

  test("Screen: the reasoning shows as one line, in full, or not at all") {
    val log = turn.take(6)
    assert(printed(log, look.copy(reasoning = ReasoningView.Off)).forall(!_.contains("Reasoning")))
    assert(printed(log, look.copy(reasoning = ReasoningView.Full)).contains("  │ Run the tests."))
  }

  test("Screen: a call that needs an approval prints its card after the summary of the step") {
    val rule = GuardRule("exec", ArgMatch.Exact(Json.Object(Chunk("command" -> text("git push origin main")))))
    val log  = Vector(
      at(1, 0, Entry.TurnStarted),
      at(2, 0, Entry.StepStarted(0)),
      at(3, 0, Entry.Acted("", "I push the branch.", Some("x"))),
      at(4, 0, call(3, 0, "exec", "command" -> text("git push origin main"))),
      at(5, 0, Entry.EffectDone(EffectId(3, 0), EffectResult.NeedsApproval(rule))),
      at(6, 0, Entry.Observed("", CellOutcome.Ok, Map.empty))
    )
    assertEquals(
      printed(log),
      Vector(
        "  I push the branch.",
        "  ▸ Ran 1 command · waits for your approval · 0.0 s  #3",
        "  ⚠ The call 5 needs your approval",
        "    exec \"git push origin main\"",
        "    /allow 5 once · /allow 5 turn · /allow 5 session · a message refuses the call"
      )
    )
  }

  test("Screen: a message during a turn, a job message and the other events print one line each") {
    val log = Vector(
      at(1, 0, Entry.TurnStarted),
      at(2, 0, Entry.Input(RequestId("r1"), "also check the tax", Map.empty, Source.User), Source.User),
      at(3, 0, Entry.Input(RequestId("r2"), "The job 3.0 ended with the exit code 0.", Map.empty, Source.Harness)),
      at(4, 0, Entry.JobsStopRequested(JobSelector.One(EffectId(3, 0)), "the person")),
      at(5, 0, Entry.TurnEnded(TurnOutcome.Aborted))
    )
    assertEquals(
      printed(log),
      Vector(
        "",
        "  ↳ The next step reads your message.",
        "● The job 3.0 ended with the exit code 0.",
        "  ■ The job 3.0 stops: the person.",
        "",
        "  ■ Stopped · 0 steps · 0 cells · 0.0 s"
      )
    )
  }

  test("Screen: an overflow of a policy call prints one line, in the plain lines and on the screen") {
    // The live check of 2026-12-09 (gap B, CODE_HARNESS_CONTEXT.md, 8.1, rule 8). DeepSeek refused a request as too
    // long, and the step sent a smaller request. The client printed nothing about it. The line does not show the text
    // of the error: the inspector shows it.
    val model = "deepseek/deepseek-chat"
    val head  = s"The provider refused a request to $model as too long"
    val error = "FAKE-ERROR-TEXT: the request is too long"
    val cases = Vector(
      OverflowFacts(
        model,
        OverflowLesson.ContextWindow(OverflowCounts(131_072L, 140_000L), 131_072L),
        OverflowResult.CalledAgain,
        error
      ) ->
        (s"$head: the request had 140,000 tokens, and the window has 131,072. The tail of this model now uses a " +
          "window of at most 131,072 tokens. The step sent a smaller request."),
      OverflowFacts(model, OverflowLesson.Part(0.5), OverflowResult.NotSmaller, error) ->
        (s"$head, with no counts in the error. The tail of this model now takes 50% of its tokens. The request did " +
          "not get smaller, so the step ended with the error."),
      // The estimate knew a smaller window before this error, so the tail keeps it, and the line gives it.
      OverflowFacts(
        model,
        OverflowLesson.ContextWindow(OverflowCounts(65_536L, 70_000L), 40_000L),
        OverflowResult.RefusedAgain,
        error
      ) ->
        (s"$head: the request had 70,000 tokens, and the window has 65,536. The tail of this model now uses a " +
          "window of at most 40,000 tokens. The smaller request got this error too, so the step ended with it."),
      OverflowFacts(model, OverflowLesson.Part(0.25), OverflowResult.NoRequest, error) ->
        (s"$head, with no counts in the error. The tail of this model now takes 25% of its tokens. The step could " +
          "not make a new request, so it ended with the error of that request."),
      // The decision of 2026-12-10: the counts and the characters of the refused request give its ratio.
      OverflowFacts(
        model,
        OverflowLesson.WindowAndRatio(OverflowCounts(131_072L, 140_000L), 280_350L, 131_072L, 280_350.0 / 140_000),
        OverflowResult.CalledAgain,
        error
      ) ->
        (s"$head: the request had 140,000 tokens, and the window has 131,072. The tail of this model now uses a " +
          "window of at most 131,072 tokens, and 2.00 characters for each token: the refused request had 280,350 " +
          "characters. The step sent a smaller request.")
    )
    cases.foreach { (facts, words) =>
      val log = Vector(at(1, 0, Entry.TurnStarted), at(2, 0, Entry.StepStarted(0)), at(3, 0, Entry.Overflowed(facts)))
      assertEquals(entryText(log.last), Some(words))
      // A call again is a repair, so its line is a note. An overflow that ended the step is a warning.
      val (glyph, tone) = if facts.result == OverflowResult.CalledAgain then ("↳", Tone.Dim) else ("⚠", Tone.Warn)
      assertEquals(printed(log), Vector(s"  $glyph $words"))
      val rows = Screen.after(screenOf(log.take(2)), log.last, look)._2
      assertEquals(rows.flatMap(_.spans.map(_.tone)).toSet, Set(tone), words)
    }
  }

  test("Screen: the end of a job prints no line, because /jobs shows it and a job with report sends a message") {
    val log = Vector(
      at(1, 0, Entry.JobEnded(EffectId(3, 0), JobEnd.Exited(0))),
      at(2, 0, Entry.Input(RequestId("r2"), "The job 3.0 exited with the code 0.", Map.empty, Source.Harness)),
      at(3, 0, Entry.JobEnded(EffectId(3, 1), JobEnd.Stopped))
    )
    assertEquals(printed(log), Vector("● The job 3.0 exited with the code 0."))
    assertEquals(entryText(log(0)), None)
    assertEquals(entryText(log(2)), None)
  }

  test("Screen: the end of a turn names each outcome") {
    def end(outcome: TurnOutcome): String =
      printed(Vector(at(1, 0, Entry.TurnStarted), at(2, 63_000, Entry.TurnEnded(outcome)))).last
    assertEquals(end(TurnOutcome.Exhausted), "  Step limit · 0 steps · 0 cells · 1 m 3 s")
    assertEquals(end(TurnOutcome.Failed("no model")), "  ✗ Failed: no model · 0 steps · 0 cells · 1 m 3 s")
    assertEquals(end(TurnOutcome.Crashed), "  ✗ The turn crashed · 0 steps · 0 cells · 1 m 3 s")
  }

  test("Screen: a turn that ends by submit prints the value as the reply, then the end line") {
    // Live session 8b418720 (2026-11-16): two turns ended by submit, and the screen showed no result.
    val value = "Rust 1.97.1 gives the same error.\nNo fix works yet."
    val log   = Vector(
      at(1, 1_000, Entry.TurnStarted),
      at(2, 1_100, Entry.StepStarted(0)),
      at(3, 2_000, Entry.Acted("", "I'll try one more build.", Some("submit(\"...\")"))),
      at(4, 2_500, Entry.Observed(s"The cell submitted \"$value\".", CellOutcome.Submitted(text(value)), Map.empty)),
      at(5, 2_500, Entry.TurnEnded(TurnOutcome.Submitted(text(value))))
    )
    assertEquals(
      printed(log).drop(2),
      Vector(
        "",
        "● Rust 1.97.1 gives the same error.",
        "  No fix works yet.",
        "",
        "  Done · submitted · 1 step · 1 cell · 1.5 s"
      )
    )
    // A value that is not a text prints as JSON.
    val record = Json.Object(("lines", Json.Number(42)))
    val ended  =
      printed(Vector(at(1, 0, Entry.TurnStarted), at(2, 1_000, Entry.TurnEnded(TurnOutcome.Submitted(record)))))
    assert(ended.contains(s"● ${record.print}"), ended.mkString("\n"))
  }

  test("Screen: a command shows each hidden character as an escape, on one line") {
    val log = turn.take(3) ++ Vector(
      at(4, 2_100, call(3, 0, "exec", "command" -> text("echo a‮b\nls"))),
      at(5, 2_200, done(3, 0, "ok")),
      at(6, 2_300, Entry.Observed("", CellOutcome.Ok, Map.empty))
    )
    val rows = printed(log, look.copy(detail = Detail.Full))
    assert(rows.exists(_.contains("$ echo a\\u202eb (+1 line)")), rows.mkString("\n"))
  }

  // ── The live block ──

  test("Screen: during the call to the policy, the live block is only the status line, with no label") {
    val live = Screen.live(screenOf(turn.take(2)), state, 10_100, look, None)
    assert(live.busy)
    assertEquals(live.rows.map(_.plain.drop(2)), Vector("9 s · step 1 of 10 · ctrl-c stops"))
    assertEquals(live.title, "● dspy4s · shop")
  }

  test("Screen: the status line gives the memory summaries before the call to the policy, and a stop") {
    val memory = Screen.live(screenOf(turn.take(2)), state, 3_000, look, Some(Activity.MemorySummaries(2, 5)))
    assert(
      memory.rows.last.plain.contains("step 1 of 10 · the memory: 2 of 5 summaries · ctrl-c stops"),
      memory.toString
    )
    val stop    = screenOf(turn.take(2) :+ at(3, 1_200, Entry.StopRequested("the person")))
    val stopped = Screen.live(stop, state, 3_000, look, None)
    assert(stopped.rows.last.plain.contains("the turn stops"), stopped.toString)
  }

  test("Screen: an open cell shows its text, its code and its calls") {
    val live = Screen.live(screenOf(turn.take(4)), state, 5_100, look, None)
    val rows = live.rows.map(_.plain)
    assertEquals(
      rows.take(3),
      Vector("  I'll run the tests of the cart first.", "  ▾ Cell #3", "    │ exec(\"sbt cart/test\")")
    )
    assert(rows(3).startsWith("    ") && rows(3).endsWith(" $ sbt cart/test"), rows(3))
    assert(
      rows(4).endsWith("4 s · step 1 of 10 · ctrl-c stops · ctrl-o details"),
      rows(4)
    )
  }

  // ── The draft of a step (CLI_SCREEN.md, 13) ──

  test("Screen: during the call to the policy, the live block shows the draft above the status line") {
    val live = Screen.live(screenOf(turn.take(2)), state, 10_100, look, None, Some(drafted))
    val rows = live.rows.map(_.plain)
    assertEquals(rows.init, Vector(s"  ▸ Reasoning · ${thought.length} characters", "  I'll read the file."))
    assertEquals(rows.last.drop(2), "9 s · step 1 of 10 · ctrl-c stops")
  }

  test("Screen: the view of the reasoning sets the reasoning of a draft: none, its size, or its last lines") {
    def rows(view: ReasoningView): Vector[String] =
      Screen.live(screenOf(turn.take(2)), state, 10_100, look.copy(reasoning = view), None, Some(drafted))
        .rows.map(_.plain).init
    assertEquals(rows(ReasoningView.Off), Vector("  I'll read the file."))
    assertEquals(
      rows(ReasoningView.Short),
      Vector(
        "  │ … +1 line",
        "  │ the second line",
        "  │ the third line",
        "  │ the fourth line",
        "  I'll read the file."
      )
    )
    val long = (1 to 20).map(i => s"line $i").mkString("\n")
    val full = Screen.live(
      screenOf(turn.take(2)),
      state,
      10_100,
      look.copy(reasoning = ReasoningView.Full),
      None,
      Some(Draft(long, ""))
    ).rows.map(_.plain).init
    assertEquals(full, "  │ … +8 lines" +: (9 to 20).map(i => s"  │ line $i").toVector)
  }

  test("Screen: a long text of a draft shows its last 16 lines, with a note of the lines above them") {
    val text = (1 to 30).map(i => s"line $i").mkString("\n")
    val rows = Screen.live(screenOf(turn.take(2)), state, 10_100, look, None, Some(Draft("", text))).rows.map(_.plain)
    assertEquals(rows.init, "  … +14 lines" +: (15 to 30).map(i => s"  line $i").toVector)
  }

  test("Screen: a draft with no text and no reasoning shows only the status line") {
    val live = Screen.live(screenOf(turn.take(2)), state, 10_100, look, None, Some(Draft.empty))
    assertEquals(live.rows.map(_.plain.drop(2)), Vector("9 s · step 1 of 10 · ctrl-c stops"))
  }

  test("Screen: a step with its Acted shows its own text and cell, and not the draft") {
    val log = turn.take(4)
    assertEquals(
      Screen.live(screenOf(log), state, 5_100, look, None, Some(drafted)),
      Screen.live(screenOf(log), state, 5_100, look, None, None)
    )
  }

  test("Screen: with no open turn, the live block is empty and the title has no mark") {
    val live = Screen.live(screenOf(turn), state, 20_000, look, None)
    assertEquals(live, Live(Vector.empty, busy = false, title = "dspy4s · shop"))
  }

  test("Screen: the code of an open cell shows at most 8 lines, and the full detail shows all of them") {
    val code = (1 to 12).map(i => s"val a$i = $i").mkString("\n")
    val open = screenOf(Vector(
      at(1, 0, Entry.TurnStarted),
      at(2, 0, Entry.StepStarted(0)),
      at(3, 0, Entry.Acted("", "", Some(code)))
    ))
    val compact = Screen.live(open, state, 0, look, None).rows.map(_.plain)
    assertEquals(compact.count(_.startsWith("    │ val")), 8)
    assert(compact.contains("    │ … +4 lines"), compact.mkString("\n"))
    val full = Screen.live(open, state, 0, look.copy(detail = Detail.Full), None).rows.map(_.plain)
    assertEquals(full.count(_.startsWith("    │ val")), 12)
  }

  // ── The footer and /show ──

  test("Screen: the footer gives the folder, the mode, the model, the memory, the jobs and the calls that wait") {
    val rule = GuardRule("exec", ArgMatch.AnyArgs)
    val work = state.edit(
      config = state.config.copy(mode = WorkRuntime.workMode, model = ModelChoice("example-model", Map.empty)),
      closed = false,
      pending = Set(rule)
    )
    assertEquals(
      Screen.footer(work, Some(MemoryUse(12_300, 48_000)), 1, "/home/a", Glyphs.unicode).plain,
      "  ~/code/shop · work mode · example-model · memory 12k of 48k chars · 1 job · 1 call waits"
    )
    val plain = state.edit(config = state.config.copy(mode = Mode.readOnly, model = ModelChoice("m", Map.empty)))
    assertEquals(
      Screen.footer(plain, None, 0, "/elsewhere", Glyphs.unicode).plain,
      "  /home/a/code/shop · read-only mode · m"
    )
  }

  test("Screen: /show gives a cell or a call in full, and an error for an unknown id") {
    val screen = screenOf(turn)
    val cell   = Screen.show(screen, "3", look).map(_.map(_.plain)).getOrElse(fail("no cell"))
    assertEquals(cell.head, "  ▾ Ran 1 command · exit 1 · 4.4 s  #3")
    val one = Screen.show(screen, "3.0", look).map(_.map(_.plain)).getOrElse(fail("no call"))
    assertEquals(
      one,
      Vector(
        "  ✗ $ sbt cart/test · exit 1 · 4.2 s  #3.0",
        "    [error] Failed: Total 14, Failed 2",
        "    [exit code 1]"
      )
    )
    assertEquals(Screen.show(screen, "99", look), Left("The session has no cell 99 and no call 99."))
    assertEquals(Screen.of(turn), screen)
  }

  // In a live run of 2026-11-16, a cell made 251,090 guest calls, and the client could not open the session: each
  // EffectDone mapped all the calls of the cell, so the time grew with the square of the calls.
  test("Screen: a cell with 150,000 calls draws in linear time") {
    val calls = 150_000
    val body  = (0 until calls).toVector.flatMap(n => Vector(call(3, n, "now"), done(3, n, "1")))
    val log   =
      (Vector(
        Entry.TurnStarted,
        Entry.StepStarted(0),
        Entry.Acted("", "I loop.", Some("x"))
      ) ++ body :+ Entry.Observed("", CellOutcome.Ok, Map.empty)).zipWithIndex.map((entry, i) => at(i + 1L, 0, entry))
    val start = System.nanoTime()
    val rows  = printed(log)
    val spent = (System.nanoTime() - start) / 1_000_000
    assert(rows.nonEmpty)
    assert(spent < 5_000, s"the screen took $spent ms for $calls calls")
  }

  // ── The Markdown of the text of the model (CLI_SCREEN.md, 15) ──

  /** The rows that the entries of `log` print, with their spans. */
  private def printedRows(log: Vector[Logged], with_ : Look): Vector[Row] =
    log.foldLeft((Screen.empty, Vector.empty[Row])) { case ((screen, out), logged) =>
      val (next, rows) = Screen.after(screen, logged, with_)
      (next, out ++ rows)
    }._2

  private def replied(text: String): Vector[Logged] =
    Vector(at(1, 0, Entry.TurnStarted), at(2, 0, Entry.StepStarted(0)), at(3, 1_000, Entry.Acted("", text, None)))

  test("Screen: the reply shows its Markdown after the reply mark, wrapped to the width of the look less 2") {
    val rows = printedRows(replied("**Done**: the file has two lines of text now."), look.copy(width = 24))
    assertEquals(rows.map(_.plain), Vector("", "● Done: the file has two", "  lines of text now."))
    assertEquals(
      rows(1),
      Row(Vector(
        Span("● ", Tone.Accent),
        Span("Done", Tone.Plain, Set(Mark.Bold)),
        Span(": the file has two", Tone.Plain)
      ))
    )
    assert(rows.forall(_.plain.length <= 24), rows.map(_.plain).mkString("\n"))
  }

  test("Screen: the text of a step before its cell shows its Markdown, and the code and output of the cell do not") {
    val log = Vector(
      at(1, 0, Entry.TurnStarted),
      at(2, 0, Entry.StepStarted(0)),
      at(3, 0, Entry.Acted("", "I'll read `notes.txt` **first**.", Some("val s = \"**x**\""))),
      at(4, 1_000, Entry.Observed("*a* `b`", CellOutcome.Ok, Map.empty))
    )
    val rows = printed(log, look.copy(detail = Detail.Full))
    assert(rows.contains("  I'll read notes.txt first."), rows.mkString("\n"))
    assert(rows.contains("    │ val s = \"**x**\""), rows.mkString("\n"))
    assert(rows.exists(_.contains("*a* `b`")), rows.mkString("\n"))
  }

  test("Screen: the draft shows the last rows of its rendered text, with no mark of Markdown") {
    val draft = Draft("", "[[ ## text ## ]]\n**Bold** start\n\n- one\n- two")
    val rows  = Screen.live(screenOf(turn.take(2)), state, 10_100, look, None, Some(draft)).rows.map(_.plain).init
    assertEquals(rows, Vector("  Bold start", "", "  • one", "  • two"))
  }

  test("Screen: a submitted text shows as Markdown, and a message of another session keeps its marks") {
    val submitted = printed(Vector(
      at(1, 0, Entry.TurnStarted),
      at(2, 0, Entry.StepStarted(0)),
      at(3, 0, Entry.Acted("", "", Some("submit(\"x\")"))),
      at(4, 0, Entry.Observed("", CellOutcome.Submitted(Json.String("**x** done")), Map.empty)),
      at(5, 1_000, Entry.TurnEnded(TurnOutcome.Submitted(Json.String("**x** done"))))
    ))
    assert(submitted.contains("● x done"), submitted.mkString("\n"))
    val told =
      val child = Source.Child(SessionId("s9"))
      printed(Vector(at(1, 0, Entry.Input(RequestId("r"), "**hi** `there`", Map.empty, child), child)))
    assertEquals(told, Vector("● [the session s9] **hi** `there`"))
  }

  test("Screen: the ASCII glyphs give rows with no character outside ASCII") {
    val ascii = look.copy(glyphs = Glyphs.ascii, detail = Detail.Full)
    val rows  = printed(turn, ascii) ++
      Screen.live(screenOf(turn.take(4), ascii), state, 5_100, ascii, None).rows.map(_.plain)
    assert(rows.forall(_.forall(_ < 128)), rows.filterNot(_.forall(_ < 128)).mkString("\n"))
  }
