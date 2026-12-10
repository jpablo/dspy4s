package dspy4s.harness

import dspy4s.harness.ClientCommand.Kind
import dspy4s.harness.guest.NeedsApproval
import dspy4s.harness.kernel.*
import dspy4s.harness.repl.Bindings
import zio.blocks.schema.json.Json

import scala.collection.mutable.ListBuffer

/** The laws of `command(line)` (phase 2 of the manual, the request of 2026-12-02): which lines a cell can run, the
  * approval of the person before a change, and the record of each call.
  */
class ClientCommandLaws extends munit.FunSuite:

  /** A journal of a session of the person with `guard`, with an open cell. */
  private def inCell(guard: Guard, owner: Owner = Owner.User): MemoryJournal =
    val j = Support.journal()
    Support.open(j, Support.config(kind = TurnKind.Chat).copy(guard = guard, owner = owner))
    j.commitEntries(Entry.StepStarted(0)): Unit
    j.run(TestStates.commitOf(j.state, Entry.Acted("", "", Some("code"))), Source.Policy): Unit
    j

  private def started(j: Journal): Vector[(String, Json)] =
    j.log.map(_.entry).collect { case Entry.EffectStarted(_, op, args) => (op, args) }

  private def personOnly(line: String): Unit =
    ClientCommand.kindOf(line) match
      case Kind.PersonOnly(reason) => assert(reason.nonEmpty, line)
      case other                   => fail(s"$line is $other")

  // The lines of the models (docs/code-harness/PROVIDERS.md, 7): the model can see each one, and can change the model
  // of its session and the models of the files with the approval of the person. A /providers line with a word can
  // hold a key, so only the person types it.
  test(
    "Commands: /model, /models and /providers are views, a change of a model needs approval, and a provider is the person's"
  ) {
    Vector("/model", "/models", "/models --all", "/providers").foreach(line =>
      assertEquals(ClientCommand.kindOf(line), Kind.View, line)
    )
    Vector(
      "/model deepseek/deepseek-flash",
      "/models enable m1",
      "/models disable m1",
      "/models add a m9",
      "/models refresh",
      "/models default m1"
    ).foreach(line => assertEquals(ClientCommand.kindOf(line), Kind.Change, line))
    Vector("/providers add a http://fake.invalid/v1", "/providers key a", "/providers import", "/providers remove a")
      .foreach(personOnly)
  }

  test(
    "Commands: /strategy is a view, and /strategy NAME is a change, so the guard of a work session asks the person"
  ) {
    // CODE_HARNESS_CONTEXT.md, 8.1, rule 9.
    assertEquals(ClientCommand.kindOf("/strategy"), Kind.View)
    assertEquals(ClientCommand.kindOf("/strategy MemoryTree"), Kind.Change)
    assertEquals(ClientCommand.kindOf("/strategy a b"), Kind.Unknown)
  }

  test("Commands: the views, the changes, the commands of the person and the other lines") {
    Vector("/status", " /config ", "/jobs", "/reasoning", "/goal").foreach(line =>
      assertEquals(ClientCommand.kindOf(line), Kind.View, line)
    )
    Vector(
      "/reasoning high",
      "/goal set Fix the build",
      "/goal off",
      "/inspect",
      "/inspect on",
      "/inspect off"
    ).foreach(line =>
      assertEquals(ClientCommand.kindOf(line), Kind.Change, line)
    )
    // The kernel starts a goal loop only for the person, and it refuses /close during a turn (choice of 2026-12-02).
    Vector(
      "/goal on",
      "/goal on 5",
      "/close",
      "/close merged",
      "/allow",
      "/allow 3 turn",
      "/stop",
      "/stopall",
      "/stopjob 1.0",
      "/quit",
      "/wait 5",
      "/reasoning-display full",
      "/reasoning-display",
      "/help",
      "/show 3",
      "/sessions",
      "/open abc",
      "/reopen abc",
      "/controller"
    ).foreach(personOnly)
    Vector(
      "",
      "hello",
      "/reasoning high low",
      "/effort",
      "/effort high",
      "/goal set",
      "/status now",
      "/nothing"
    ).foreach(line =>
      assertEquals(ClientCommand.kindOf(line), Kind.Unknown, line)
    )
  }

  test("Commands: a view runs at once, a change waits for the person, and each record holds the line and its kind") {
    val j        = inCell(Guard(Vector(ClientCommand.AskRule)))
    val recorder = Recorder(j)
    recorder.startCell(j.log.last.seq)
    val ran  = ListBuffer[String]()
    val turn = JournalTurn(
      j,
      () => 5L,
      HarnessManual.pieceChars(HarnessLimits().maxObservation),
      ZoomSource(),
      line =>
        (ran += line): Unit; s"the text of $line"
    )
    val bound = recorded(Bindings(turn = turn), recorder)
    assertEquals(bound.turn.command(" /status "), "the text of /status")
    intercept[NeedsApproval](bound.turn.command("/reasoning high")): Unit
    assertEquals(ran.toVector, Vector("/status"))
    val calls = started(j)
    assertEquals(calls.map(_._1), Vector("command", "command"))
    assert(calls.head._2.toString.contains("/status") && calls.head._2.toString.contains(ClientCommand.ViewWord))
    assert(calls(1)._2.toString.contains(ClientCommand.ChangeWord), calls(1)._2.toString)
    assert(j.state.pending.exists(_.op == "command"), j.state.pending.toString)
  }

  // The request of 2026-12-02: /effort is now /reasoning, so the refusal of an old name tells the new one.
  test("Commands: the refusal of /effort names /reasoning") {
    val hint = ClientCommand.refusal("/effort high").getOrElse(fail("no refusal"))
    assert(hint.contains("/effort is now /reasoning. Type /reasoning high."), hint)
  }

  test("Commands: a line that a cell cannot run fails with its reason, and the journal has no record of it") {
    val j        = inCell(Guard.allowAll)
    val recorder = Recorder(j)
    recorder.startCell(j.log.last.seq)
    val bound = recorded(
      Bindings(turn =
        JournalTurn(
          j,
          () => 5L,
          HarnessManual.pieceChars(HarnessLimits().maxObservation),
          ZoomSource(),
          line => s"ran $line"
        )
      ),
      recorder
    )
    val loop = intercept[IllegalArgumentException](bound.turn.command("/goal on 5"))
    assert(loop.getMessage.contains("only the person starts a goal loop"), loop.getMessage)
    val other = intercept[IllegalArgumentException](bound.turn.command("/nothing"))
    assert(other.getMessage.contains("is not a command that a cell can run"), other.getMessage)
    assertEquals(started(j), Vector.empty)
  }

  test("Commands: a session that the person does not own runs no change, and a session with no client runs none") {
    val owned = JournalTurn(
      inCell(Guard.allowAll, Owner.Session(SessionId("controller"))),
      () => 5L,
      HarnessManual.pieceChars(HarnessLimits().maxObservation),
      ZoomSource(),
      l => s"ran $l"
    )
    assertEquals(owned.command("/status"), "ran /status")
    val change = intercept[IllegalArgumentException](owned.command("/reasoning high"))
    assert(change.getMessage.contains("only a session that the person owns"), change.getMessage)
    val alone = JournalTurn(inCell(Guard.allowAll), () => 5L, HarnessManual.pieceChars(HarnessLimits().maxObservation))
    val none  = intercept[IllegalArgumentException](alone.command("/status"))
    assert(none.getMessage.contains("no terminal client"), none.getMessage)
  }
