package dspy4s.harness.kernel

import TestStates.*
import Moves.{recordProof, startCall}

import munit.ScalaCheckSuite
import org.scalacheck.Prop.forAll
import dspy4s.harness.guest.StrategyName
import zio.blocks.schema.json.Json

import Fixtures.*
import Schedules.*

/** The table of `decide` (4.5), and the laws Input, Log, Language and Rest of 4.7. */
class DecideLaws extends ScalaCheckSuite:

  private val rule = GuardRule("exec", ArgMatch.Exact(args))

  // A session in a cell whose `spawn` started a job, the same session after the end of the turn, and in its release.
  private val job       = EffectId(cell, 0)
  private val spawned   = commit(inCell, Vector(Entry.EffectStarted(job, "spawn", args)))
  private val afterTurn = commit(
    spawned,
    Vector(
      Entry.EffectDone(job, EffectResult.Value(args, "job")),
      Entry.Observed("", CellOutcome.Ok, Map.empty),
      Entry.TurnEnded(TurnOutcome.Replied("started"))
    )
  )
  private val releasing     = commit(afterTurn, Vector(Entry.Releasing(Vector.empty)))
  private def endOf(n: Int) = Command.RecordJobEnd(job, JobEnd.Exited(n))

  // ── Each row of the table of 4.5, and the rules for `Commit` ──

  test("Decide table: Activate commits repair(s), then Activated") {
    assertEquals(
      decide(Command.Activate(versions, config()), inCell),
      Right(repair(inCell).map(_.entry) :+ activated())
    )
  }

  test("Decide table: Activate with an input that waits also commits TurnStarted") {
    assertEquals(
      decide(Command.Activate(versions, config()), inTurn),
      Right(repair(inTurn).map(_.entry) ++ Vector(activated(), Entry.TurnStarted))
    )
  }

  test("Decide table: a Send with a known request id commits nothing") {
    assertEquals(decide(Command.Send(RequestId("r1"), "again", Map.empty), inTurn), Right(Vector.empty))
  }

  test("Decide table: a Send to a session that has ended commits nothing and gets SessionClosed") {
    assertEquals(decide(Command.Send(RequestId("r2"), "hi", Map.empty), ended), Left(Rejection.SessionClosed))
  }

  test("Decide table: a Send with no open turn commits Input and TurnStarted") {
    val values = Map("x" -> Json.String("1"))
    assertEquals(
      decide(Command.Send(RequestId("r2"), "hi", values), idle),
      Right(Vector(Entry.Input(RequestId("r2"), "hi", values, Source.User), Entry.TurnStarted))
    )
  }

  test("Decide table: a Send in a turn commits only the Input") {
    assertEquals(
      decide(Command.Send(RequestId("r2"), "more", Map.empty), inTurn),
      Right(Vector(Entry.Input(RequestId("r2"), "more", Map.empty, Source.User)))
    )
  }

  test("Decide table: a Commit of entries that are valid at their place commits them") {
    assertEquals(decide(commitOf(inTurn, Entry.StepStarted(0)), inTurn), Right(Vector(Entry.StepStarted(0))))
  }

  test("Decide table: a DerivedRead is valid only during a policy call, and it changes no part of the state") {
    // The first step of a turn records the build number of the derived data that it read (7.2, choice 3).
    val read     = Entry.DerivedRead(DerivationName.Memory, 7L)
    val inPolicy = commit(inTurn, Vector(Entry.StepStarted(0)))
    assertEquals(decide(commitOf(inPolicy, read), inPolicy), Right(Vector(read)))
    assertEquals(commit(inPolicy, Vector(read)), inPolicy.edit(nextSeq = inPolicy.nextSeq + 1))
    Vector(inTurn, inCell, afterTurn, releasing).foreach { s =>
      assertEquals(checkedMove(s, read).left.map(_.entry), Left(read))
    }
  }

  test("Decide table: a PromptRecorded is valid only during a policy call, and it changes no part of the state") {
    // The policy call of a step records its fields (docs/code-harness/PROMPT_PARTS.md, 4.3).
    val field    = PromptField("task", "The folder.\n\nFAKE-SHELL", Vector(PromptPart(0, 11, Vector("folder"))))
    val recorded = Entry.PromptRecorded(Vector(field))
    val inPolicy = commit(inTurn, Vector(Entry.StepStarted(0)))
    assertEquals(decide(commitOf(inPolicy, recorded), inPolicy), Right(Vector(recorded)))
    assertEquals(commit(inPolicy, Vector(recorded)), inPolicy.edit(nextSeq = inPolicy.nextSeq + 1))
    val both = Vector(Entry.DerivedRead(DerivationName.Memory, 7L), recorded)
    assertEquals(decide(commitOf(inPolicy, both*), inPolicy), Right(both))
    Vector(inTurn, inCell, afterTurn, releasing).foreach { s =>
      assertEquals(checkedMove(s, recorded).left.map(_.entry), Left(recorded))
    }
    assertEquals(field.texts, Vector(Vector("folder") -> "The folder."))
    // A part that does not fit in the text is left out.
    assertEquals(field.copy(text = "The").texts, Vector.empty)
  }

  test("Decide table: an Overflowed is valid only during a policy call, and it changes no part of the state") {
    // The live check of 2026-12-09 (gap B): the effects record an overflow error of the policy call of a step, what
    // the estimate learned, and what the step did (CODE_HARNESS_CONTEXT.md, 8.1, rule 8). The call again of the step
    // then commits the reads of its update, so the entries of a step can follow the overflow.
    val overflowed = Entry.Overflowed(
      OverflowFacts(
        "fake-provider/fake-model",
        OverflowLesson.ContextWindow(OverflowCounts(90_000L, 95_000L), 90_000L),
        OverflowResult.CalledAgain,
        "FAKE-OVERFLOW: the request is too long"
      )
    )
    val inPolicy = commit(inTurn, Vector(Entry.StepStarted(0)))
    assertEquals(
      checkedMove(inPolicy, overflowed).map(_.after),
      Right(inPolicy.edit(nextSeq = inPolicy.nextSeq + 1)),
      "an Overflowed after the StepStarted of a step"
    )
    val after = Vector(overflowed, Entry.DerivedRead(DerivationName.Memory, 7L), Entry.PromptRecorded(Vector.empty))
    assertEquals(checkedMoves(inPolicy, after).map(_.size), Right(3))
    Vector(inTurn, inCell, afterTurn, releasing).foreach { s =>
      assertEquals(checkedMove(s, overflowed).left.map(_.entry), Left(overflowed))
    }
  }

  test("Decide table: a Counted is valid only during a policy call, and it changes no part of the state") {
    // CODE_HARNESS_CONTEXT.md, 8.5, invariant I5: the effects record the tokens of the request of a policy call and the
    // estimate of the tail for it, after the call and before the Acted of the step.
    val counted  = Entry.Counted(CountFacts("fake-provider/fake-model", 12_000L, 11_500L, 9_000L))
    val inPolicy = commit(inTurn, Vector(Entry.StepStarted(0)))
    assertEquals(
      checkedMove(inPolicy, counted).map(_.after),
      Right(inPolicy.edit(nextSeq = inPolicy.nextSeq + 1)),
      "a Counted after the StepStarted of a step"
    )
    Vector(inTurn, inCell, afterTurn, releasing).foreach { s =>
      assertEquals(checkedMove(s, counted).left.map(_.entry), Left(counted))
    }
  }

  test(
    "Decide table: a ReasoningProved is valid at each place of an open session, and it changes no part of the state"
  ) {
    // The host records a proof of native reasoning during a call of the model (docs/code-harness/PROVIDERS.md, 15.2).
    val proof    = ReasoningProof("openai", "gpt-6-luna", ReasoningSign.Tokens(335), "~/p/openai.json", wrote = true)
    val proved   = Entry.ReasoningProved(proof)
    val inPolicy = commit(inTurn, Vector(Entry.StepStarted(0)))
    Vector(inTurn, inPolicy, inCell, afterTurn, releasing).foreach { s =>
      assertEquals(decide(commitOf(s, proved), s), Right(Vector(proved)))
      assertEquals(commit(s, Vector(proved)), s.edit(nextSeq = s.nextSeq + 1))
      assertEquals(
        s.asOpen.map(open => checkedMove(s, proved).map(_.after) == Right(open.recordProof(proof).after)),
        Some(true)
      )
    }
    assertEquals(checkedMove(ended, proved).left.map(_.entry), Left(proved))
    assertEquals(
      proof.words,
      "openai/gpt-6-luna reasons on its own: a reply had 335 reasoning tokens. The client wrote \"nativeReasoning\": " +
        "true in ~/p/openai.json."
    )
    assertEquals(
      proof.copy(sign = ReasoningSign.Text, wrote = false).words,
      "openai/gpt-6-luna reasons on its own: a reply had a reasoning text, but ~/p/openai.json says " +
        "\"nativeReasoning\": false. Correct that line if the model reasons on its own."
    )
    assertEquals(ReasoningSign.Tokens(1).words, "a reply had 1 reasoning token")
    assertEquals(ReasoningSign.Tokens(1200).words, "a reply had 1,200 reasoning tokens")
  }

  test("Decide table: an EffectStarted with the id of an open effect is refused") {
    // A second intent with one id would replace the first, and the first would get no outcome of its own.
    val started = Entry.EffectStarted(EffectId(cell, 0), "read", args)
    val open    = commit(inCell, Vector(started))
    assertEquals(checkedMove(open, started).left.map(_.entry), Left(started))
    val other = Entry.EffectStarted(EffectId(cell, 0), "write", args)
    assertEquals(checkedMove(open, other).left.map(_.entry), Left(other))
    val next = Entry.EffectStarted(EffectId(cell, 1), "write", args)
    assertEquals(decide(commitOf(open, next), open), Right(Vector(next)))
  }

  test("Decide table: the kernel gives each call the next id of its cell, also after a closed call") {
    // A replay answers each call by its id, so one id must name one call of the cell (SESSION_STATE.md, 4.3).
    def started(n: Int) = Entry.EffectStarted(EffectId(cell, n), "read", args)
    val closed          = commit(inCell, Vector(started(0), Entry.EffectDone(EffectId(cell, 0), EffectResult.Unknown)))
    assertEquals(checkedMove(closed, started(0)).left.map(_.entry), Left(started(0)))
    assertEquals(checkedMove(closed, started(2)).left.map(_.entry), Left(started(2)))
    assertEquals(decide(commitOf(closed, started(1)), closed), Right(Vector(started(1))))
    closed.asCell.flatMap(t => Running.of(t)) match
      case Some(running) => assertEquals(running.startCall("read", args).entry, started(1))
      case None          => fail("no open cell")
  }

  test("Decide table: an Abort in a turn commits StopRequested, which clears the inputs that wait") {
    val entries = decide(Command.Abort("stop"), inTurn)
    assertEquals(entries, Right(Vector(Entry.StopRequested("stop"))))
    assertEquals(commit(inTurn, entries.getOrElse(Vector.empty)).waiting, 0)
  }

  test("Decide table: StopJobs commits JobsStopRequested, also with no open turn") {
    assertEquals(
      decide(Command.StopJobs(JobSelector.All, "stop all"), idle),
      Right(Vector(Entry.JobsStopRequested(JobSelector.All, "stop all")))
    )
  }

  test(
    "Decide table: RecordJobEnd commits JobEnded for a job of the session, in a cell, with no turn and in a release"
  ) {
    for s <- Vector(spawned, afterTurn, releasing) do
      assertEquals(decide(endOf(3), s), Right(Vector(Entry.JobEnded(job, JobEnd.Exited(3)))))
    assertEquals(
      decide(Command.RecordJobEnd(job, JobEnd.Stopped), afterTurn),
      Right(Vector(Entry.JobEnded(job, JobEnd.Stopped)))
    )
  }

  test(
    "Decide table: RecordJobEnd commits nothing for a job with an end, and for a job that the session does not have"
  ) {
    // So a job has one end in the journal.
    val done = commit(afterTurn, Vector(Entry.JobEnded(job, JobEnd.Stopped)))
    assertEquals(decide(endOf(0), done), Right(Vector.empty))
    assertEquals(decide(Command.RecordJobEnd(EffectId(cell, 1), JobEnd.Exited(0)), afterTurn), Right(Vector.empty))
    assertEquals(decide(endOf(0), idle), Right(Vector.empty))
  }

  test("Decide table: RecordJobEnd to a session that has ended commits nothing and gets SessionClosed") {
    val closed = commit(afterTurn, Vector(Entry.Ended(SessionOutcome.Parked, "done")))
    assertEquals(decide(endOf(0), closed), Left(Rejection.SessionClosed))
  }

  test("Decide table: a Commit of a JobEnded is refused, because only RecordJobEnd gives it") {
    // A worker commits through `Commit`, and only the host sees the end of a job.
    val end = Entry.JobEnded(job, JobEnd.Exited(0))
    for s <- Vector(spawned, afterTurn) do assertEquals(checkedMove(s, end).left.map(_.entry), Left(end))
  }

  test("Decide table: a Grant with a known request id commits nothing") {
    assertEquals(decide(Command.Grant(RequestId("r1"), rule, GrantLifetime.Once), inTurn), Right(Vector.empty))
  }

  test("Decide table: a Grant to a session that has ended commits nothing and gets SessionClosed") {
    assertEquals(decide(Command.Grant(RequestId("g1"), rule, GrantLifetime.Once), ended), Left(Rejection.SessionClosed))
  }

  test(
    "Decide table: a Grant that answers a pending call commits Granted, an Input and, with no open turn, TurnStarted"
  ) {
    val asked = folded(
      journal(
        (cellEntries(config(guard = Guard(Vector(VerdictRule(rule, Verdict.Ask))))) ++ Vector(
          Entry.EffectStarted(EffectId(cell, 0), "exec", args),
          Entry.EffectDone(EffectId(cell, 0), EffectResult.NeedsApproval(rule)),
          Entry.Observed("", CellOutcome.Failed("NeedsApproval"), Map.empty),
          Entry.TurnEnded(TurnOutcome.Replied("May I push?"))
        ))*
      )
    )
    val request = RequestId("g1")
    assertEquals(
      decide(Command.Grant(request, rule, GrantLifetime.Once), asked),
      Right(
        Vector(
          Entry.Granted(request, rule, GrantLifetime.Once),
          Entry.Input(request, approvedText(rule), Map.empty, Source.Harness),
          Entry.TurnStarted
        )
      )
    )
  }

  test("Decide table: a Grant with no pending call commits only Granted, and it starts no turn") {
    val request = RequestId("g1")
    assertEquals(
      decide(Command.Grant(request, rule, GrantLifetime.Turn), idle),
      Right(Vector(Entry.Granted(request, rule, GrantLifetime.Turn)))
    )
  }

  // The model of the configuration with another reasoning effort (CLI_SCREEN.md, 14.4).
  private def withEffort(level: String): ModelChoice =
    ModelChoice("model", Map("reasoning_effort" -> Json.String(level)))

  test("Decide table: ChangeModel commits ModelChanged with no turn, in a turn and in a cell") {
    val model = withEffort("high")
    for s <- Vector(idle, inTurn, inCell) do
      assertEquals(decide(Command.ChangeModel(model), s), Right(Vector(Entry.ModelChanged(model))))
  }

  test("Decide table: ChangeModel to a session that has ended commits nothing and gets SessionClosed") {
    assertEquals(decide(Command.ChangeModel(withEffort("high")), ended), Left(Rejection.SessionClosed))
  }

  test("Decide table: ChangeModel with the model of the session commits nothing") {
    val same = commit(idle, Vector(Entry.ModelChanged(withEffort("low"))))
    assertEquals(decide(Command.ChangeModel(withEffort("low")), same), Right(Vector.empty))
    assertEquals(decide(Command.ChangeModel(idle.config.model), idle), Right(Vector.empty))
  }

  test("Decide table: a Commit of a ModelChanged is refused, because only ChangeModel gives it") {
    // A worker commits through `Commit`, and only a client changes the model.
    val changed = Entry.ModelChanged(withEffort("high"))
    for s <- Vector(idle, inTurn) do assertEquals(checkedMove(s, changed).left.map(_.entry), Left(changed))
  }

  // The rule of the strategy (CODE_HARNESS_CONTEXT.md, 8.1, rule 9): a person changes it as the model.
  private def other: StrategyName = StrategyName.PrefixSummary

  test("Decide table: ChangeStrategy commits StrategyChanged with no turn, in a turn and in a cell") {
    for s <- Vector(idle, inTurn, inCell) do
      assertNotEquals(s.config.strategy, other)
      assertEquals(decide(Command.ChangeStrategy(other), s), Right(Vector(Entry.StrategyChanged(other))))
  }

  test("Decide table: ChangeStrategy to a session that has ended commits nothing and gets SessionClosed") {
    assertEquals(decide(Command.ChangeStrategy(other), ended), Left(Rejection.SessionClosed))
  }

  test("Decide table: ChangeStrategy with the strategy of the session commits nothing") {
    assertEquals(decide(Command.ChangeStrategy(idle.config.strategy), idle), Right(Vector.empty))
    val same = commit(idle, Vector(Entry.StrategyChanged(other)))
    assertEquals(same.config.strategy, other)
    assertEquals(decide(Command.ChangeStrategy(other), same), Right(Vector.empty))
  }

  test("Decide table: a Commit of a StrategyChanged is refused, because only ChangeStrategy gives it") {
    val changed = Entry.StrategyChanged(other)
    for s <- Vector(idle, inTurn) do assertEquals(checkedMove(s, changed).left.map(_.entry), Left(changed))
  }

  test("Decide table: Close commits Ended only with no open turn") {
    assertEquals(
      decide(Command.Close(SessionOutcome.Merged, "done"), idle),
      Right(Vector(Entry.Ended(SessionOutcome.Merged, "done")))
    )
    assertEquals(decide(Command.Close(SessionOutcome.Merged, "done"), inTurn), Left(Rejection.TurnOpen))
  }

  test("Decide table: after StopRequested, only outcomes can commit") {
    val stopped = commit(inCell, Vector(Entry.StopRequested("stop")))
    val intent  = Entry.EffectStarted(EffectId(cell, 0), "read", args)
    assertEquals(checkedMove(stopped, intent).left.map(_.entry), Left(intent))
    // A move of an intent from before the stop is refused too.
    assertEquals(decide(Command.Commit(Vector(moveOf(inCell, intent))), stopped), Left(Rejection.OutOfOrder(intent)))
    val outcome = Entry.Observed("", CellOutcome.Failed("stopped"), Map.empty)
    assertEquals(decide(commitOf(stopped, outcome), stopped), Right(Vector(outcome)))
  }

  // A reply that does not parse is the result of its step (CODE_HARNESS_DESIGN.md, 9; the choice of 2026-12-03).
  private def unparsed: Entry = Entry.Unparsed("Missing required output field: code", "Here are two cells.")

  test("Decide table: a Commit of Unparsed in the call to the policy commits it, and the turn goes to the next step") {
    val asked = commit(inTurn, Vector(Entry.StepStarted(0)))
    assertEquals(decide(commitOf(asked, unparsed), asked), Right(Vector(unparsed)))
    val after = commit(asked, Vector(unparsed))
    assertEquals(after.position, Position.BeforeStep(1))
    assertEquals(after.open, Map.empty)
  }

  test("Decide table: Unparsed is refused outside the call to the policy, and in a turn that stops") {
    val stopping = commit(inTurn, Vector(Entry.StepStarted(0), Entry.StopRequested("stop")))
    for s <- Vector(idle, inTurn, inCell, stopping, ended) do
      assertEquals(checkedMove(s, unparsed).left.map(_.entry), Left(unparsed), s.life.productPrefix)
    // A move from before the stop is refused too, so the stop ends the turn `Aborted`.
    val asked = commit(inTurn, Vector(Entry.StepStarted(0)))
    assertEquals(
      decide(Command.Commit(Vector(moveOf(asked, unparsed))), stopping),
      Left(Rejection.OutOfOrder(unparsed))
    )
  }

  test("Decide table: EffectStarted needs an EffectId of the current cell") {
    val late = Entry.EffectStarted(EffectId(cell - 1, 0), "write", args)
    assertEquals(checkedMove(inCell, late).left.map(_.entry), Left(late))
  }

  test("Decide table: a late EffectDone of a closed effect adds nothing") {
    // The writer made the outcome while the call was open, and a stop closed the call before the commit.
    val id     = EffectId(cell, 0)
    val open   = commit(inCell, Vector(Entry.EffectStarted(id, "read", args)))
    val late   = moveOf(open, Entry.EffectDone(id, EffectResult.Value(args, "x")))
    val closed = commit(open, Vector(Entry.EffectDone(id, EffectResult.Unknown)))
    assertEquals(decide(Command.Commit(Vector(late)), closed), Right(Vector.empty))
  }

  test("Decide table: if an input waits when TurnEnded commits, TurnStarted commits with it") {
    val answered = folded(
      journal(
        (turnEntries() ++ Vector(
          Entry.StepStarted(0),
          Entry.Acted("", "an answer", None),
          Entry.Input(RequestId("r2"), "one more", Map.empty, Source.User)
        ))*
      )
    )
    val end = Entry.TurnEnded(TurnOutcome.Replied("an answer"))
    assertEquals(decide(commitOf(answered, end), answered), Right(Vector(end, Entry.TurnStarted)))
  }

  // ── The laws of 4.7 ──

  property("Input: two Send commands with one request id give one Input") {
    forAll(states) { s =>
      val send = Command.Send(RequestId("law-input"), "hi", Map.empty)
      decide(send, s) match
        case Left(_)      => ()
        case Right(first) =>
          assertEquals(first.count { case Entry.Input(_, _, _, _) => true; case _ => false }, 1)
          assertEquals(decide(send, commit(s, first)), Right(Vector.empty))
    }
  }

  property("Log: the seq of each entry is its place in the journal, so no entry changes or goes away") {
    forAll(schedules)(run => assertEquals(run.journal.map(_.seq), run.journal.indices.map(_.toLong).toVector))
  }

  property("Language: each journal of a run is a word of the language of 4.1") {
    forAll(schedules)(run => assertEquals(grammar(run.journal), Vector.empty))
  }

  property("Language: a journal after a repair is a word of the language of 4.1") {
    forAll(schedules)(run =>
      assertEquals(grammar(append(run.journal, repair(folded(run.journal)).map(_.entry))), Vector.empty)
    )
  }

  property(
    "Rest: with no open turn, no input waits, apart from a message that the limit of the unattended turns holds"
  ) {
    forAll(states)(s => if s.position == Position.NoTurn && !held(s) then assertEquals(s.waiting, 0))
  }
