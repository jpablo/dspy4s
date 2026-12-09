package dspy4s.harness.kernel

import TestStates.*

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import zio.blocks.schema.json.Json

import Fixtures.*
import Schedules.*

/** The laws of the typed state for step 1 (SESSION_STATE.md, 3): S1 Language, S2 Same states, S5 Stop and S6 Finish. */
class TypedStateLaws extends ScalaCheckSuite:

  /** A proof of native reasoning, for the probes (docs/code-harness/PROVIDERS.md, 15.2). */
  private val proof = ReasoningProof("p", "m", ReasoningSign.Text, "~/p.json", wrote = false)

  /** The fields of the flat state. `lastCall` counts only in a cell, because the flat state kept the value of the last
    * cell after the cell.
    */
  private final case class Fields(
      config     : SessionConfig,
      nextSeq    : Long,
      position   : Position,
      stopping   : Boolean,
      closed     : Boolean,
      waiting    : Int,
      open       : Map[EffectId, OpenCall],
      lastCall   : Option[Int],
      store      : Map[String, Json],
      inputs     : Map[String, Json],
      requests   : Set[RequestId],
      grants     : Set[ActiveGrant],
      pending    : Set[GuardRule],
      lastTurn   : Long,
      jobs       : Map[EffectId, JobRecord],
      releasing  : Boolean,
      unattended : Int,
      personWaits: Boolean,
      loop       : Option[GoalLoop],
      loopEnd    : Option[LoopEnd],
      afterLoop  : Boolean
  )

  private def isCellPosition(position: Position): Boolean =
    position match
      case Position.InCell(_, _, _) => true
      case _                        => false

  private def fieldsOf(s: FlatState): Fields =
    Fields(
      s.config,
      s.nextSeq,
      s.position,
      s.stopping,
      s.closed,
      s.waiting,
      s.open,
      Option.when(isCellPosition(s.position))(s.lastCall),
      s.store,
      s.inputs,
      s.requests,
      s.grants,
      s.pending,
      s.lastTurn,
      s.jobs,
      s.releasing,
      s.unattended,
      s.personWaits,
      s.loop,
      s.loopEnd,
      s.afterLoop
    )

  private def fieldsOf(s: SessionState): Fields =
    Fields(
      s.config,
      s.nextSeq,
      s.position,
      s.stopping,
      s.closed,
      s.waiting,
      s.open,
      Option.when(isCellPosition(s.position))(s.lastCall),
      s.store,
      s.inputs,
      s.requests,
      s.grants,
      s.pending,
      s.lastTurn,
      s.jobs,
      s.releasing,
      s.unattended,
      s.personWaits,
      s.loop,
      s.loopEnd,
      s.afterLoop
    )

  private def isBeforeStep(phase: Phase): Boolean =
    phase match
      case Phase.BeforeStep(_) => true
      case _                   => false

  private def isInPolicy(phase: Phase): Boolean =
    phase match
      case Phase.InPolicy(_) => true
      case _                 => false

  private def isInCell(phase: Phase): Boolean =
    phase match
      case Phase.InCell(_, _, _, _, _) => true
      case _                           => false

  /** The table of SESSION_STATE.md, 4.4, by life and phase only. The checks of the data, for example an open call for
    * an `EffectDone`, are not in it, so a `true` here does not say that `evolve` takes the entry.
    */
  private def takes(life: Life, entry: Entry): Boolean =
    def inPhase(test: Phase => Boolean, intent: Boolean): Boolean =
      life match
        case Life.InTurn(_, phase, stopping) => test(phase) && !(intent && stopping)
        case _                               => false
    val idle = life match
      case Life.Idle(_) => true
      case _            => false
    val releasing = life match
      case Life.Releasing(_) => true
      case _                 => false
    val inTurn = life match
      case Life.InTurn(_, _, _) => true
      case _                    => false
    val closed = life == Life.Closed
    entry match
      case Entry.Activated(_, _)                                                                        => !inTurn
      case Entry.Releasing(_)                                                                           => idle
      case Entry.Released(_)                                                                            => releasing
      case Entry.Ended(_, _)                                                                            => idle || releasing
      case Entry.TurnStarted                                                                            => idle
      case Entry.StepStarted(_)                                                                         => inPhase(isBeforeStep, intent = true)
      case _: Entry.DerivedRead | Entry.PromptRecorded(_) | Entry.Acted(_, _, _) | Entry.Unparsed(_, _) =>
        inPhase(isInPolicy, intent = true)
      case Entry.EffectStarted(_, _, _)                                                => inPhase(isInCell, intent = true)
      case Entry.EffectDone(_, _) | Entry.Observed(_, _, _)                            => inPhase(isInCell, intent = false)
      case Entry.StopRequested(_)                                                      => inPhase(_ => true, intent = true)
      case Entry.TurnEnded(_)                                                          => inPhase(!isInCell(_), intent = false)
      case Entry.Input(_, _, _, _) | Entry.Granted(_, _, _) | Entry.GoalLoopStarted(_) => idle || inTurn
      case Entry.GoalChecked(_)                                                        => idle
      case Entry.ModelChanged(_) | Entry.StrategyChanged(_) | Entry.GoalChanged(_) | Entry.JobEnded(_, _) |
          Entry.JobsStopRequested(_, _) |
          Entry.ScopeRecorded(_, _) | Entry.GoalLoopEnded(_) | Entry.ReasoningProved(_) => !closed

  /** One entry of each kind, with data that fits the state `s` where data can fit. */
  private def probes(s: SessionState): Vector[Entry] =
    val cellId = s.life match
      case Life.InTurn(_, cell: Phase.InCell, _) => cell.cell
      case _                                     => 0L
    val step = s.life match
      case Life.InTurn(_, Phase.BeforeStep(i), _) => i
      case _                                      => 0
    Vector(
      activated(),
      Entry.Input(RequestId("probe"), "probe", Map.empty, Source.User),
      Entry.TurnStarted,
      Entry.StepStarted(step),
      Entry.Acted("", "", None),
      Entry.EffectStarted(EffectId(cellId, s.lastCall + 1), "op", args),
      Entry.EffectDone(s.open.keys.headOption.getOrElse(EffectId(cellId, 0)), EffectResult.Unknown),
      Entry.Observed("", CellOutcome.Ok, Map.empty),
      Entry.StopRequested("probe"),
      Entry.JobsStopRequested(JobSelector.All, "probe"),
      Entry.Granted(RequestId("probe-grant"), GuardRule("op", ArgMatch.AnyArgs), GrantLifetime.Turn),
      Entry.ScopeRecorded("head", clean = true),
      Entry.Releasing(Vector.empty),
      Entry.Released(ReleaseStep(ReleaseItem.RemoveWorktree("repo", "path"), ReleaseResult.Done)),
      Entry.TurnEnded(TurnOutcome.Aborted),
      Entry.Ended(SessionOutcome.Parked, "probe"),
      Entry.ModelChanged(ModelChoice("probe", Map.empty)),
      Entry.StrategyChanged(dspy4s.harness.guest.StrategyName.Window),
      Entry.JobEnded(EffectId(0L, 0), JobEnd.Exited(0)),
      Entry.GoalChanged("probe"),
      Entry.GoalLoopStarted(3),
      Entry.GoalChecked(GoalCheck(met = false, "", "", same = false)),
      Entry.GoalLoopEnded(LoopEnd.Off),
      Entry.DerivedRead(DerivationName.Memory, 0L),
      Entry.PromptRecorded(Vector.empty),
      Entry.ReasoningProved(proof),
      Entry.Unparsed("probe", "probe")
    )

  property("S1 Language: each journal of a run folds") {
    forAll(schedules)(run => assert(state(run.journal).isRight, state(run.journal).left.map(_.words)))
  }

  property("S1 Language: evolve refuses each entry that the table of 4.4 does not give to the life") {
    forAll(schedules) { run =>
      for s <- everyState(run); probe <- probes(s) if !takes(s.life, probe) do
        val refused = evolve(s, Logged(s.nextSeq, meta, probe))
        assertEquals(refused.left.map(_.seq), Left(s.nextSeq), s"${probe.productPrefix} in ${s.life.productPrefix}")
    }
  }

  /** One state of each life and phase. The runs of `Schedules` have no release, so the law needs these too. */
  private def everyLife: Vector[SessionState] =
    val step = turnEntries() :+ Entry.StepStarted(0)
    Vector(
      SessionState.initial,
      idle,
      folded(journal(activated(), Entry.Releasing(Vector.empty))),
      inTurn,
      folded(journal(step*)),
      inCell,
      folded(journal((step :+ Entry.Acted("", "hi", None))*)),
      folded(journal((cellEntries() :+ Entry.Observed("", CellOutcome.Submitted(Json.Null), Map.empty))*)),
      folded(journal((cellEntries() :+ Entry.StopRequested("stop"))*)),
      ended
    )

  test("S1 Language: evolve refuses each entry that the table does not give, at one state of each life and phase") {
    for s <- everyLife; probe <- probes(s) do
      if !takes(s.life, probe) then
        val refused = evolve(s, Logged(s.nextSeq, meta, probe))
        assertEquals(refused.left.map(_.seq), Left(s.nextSeq), s"${probe.productPrefix} in ${s.life}")
  }

  test("S2 Same states: the random runs have replies that did not parse, and a failed last step") {
    // So S2, S3 and the language laws also see the `Unparsed` of a step (CODE_HARNESS_DESIGN.md, 9).
    val runs    = (0L until 200L).flatMap(seed => schedules(Gen.Parameters.default, org.scalacheck.rng.Seed(seed)))
    val entries = runs.flatMap(_.journal).map(_.entry)
    assert(entries.count { case Entry.Unparsed(_, _) => true; case _ => false } > 10)
    assert(entries.contains(Entry.TurnEnded(TurnOutcome.Failed("e"))))
  }

  property("S2 Same states: the typed fold gives the fields of the flat fold after each entry of a run") {
    forAll(schedules) { run =>
      var flat  = FlatState.initial
      var typed = SessionState.initial
      for logged <- run.journal do
        flat = flatEvolve(flat, logged)
        typed = evolved(typed, logged)
        assertEquals(fieldsOf(typed), fieldsOf(flat), s"after the entry ${logged.seq} (${logged.entry.productPrefix})")
    }
  }

  test("S5 Stop: a turn that stops gives no Running value, and evolve refuses each intent in it") {
    val stopped = folded(journal((cellEntries() :+ Entry.StopRequested("stop"))*))
    stopped.life match
      case Life.InTurn(live, phase, stopping) =>
        assert(stopping)
        assert(Running.of(At[Life.InTurn[Phase]](stopped.common, Life.InTurn(live, phase, stopping))).isEmpty)
      case other => fail(s"no turn: $other")
    val intents = Vector(
      Entry.StepStarted(0),
      Entry.Acted("", "", None),
      Entry.Unparsed("", ""),
      Entry.EffectStarted(EffectId(cell, 0), "op", args),
      Entry.DerivedRead(DerivationName.Memory, 0L),
      Entry.StopRequested("again")
    )
    for intent <- intents do assert(evolve(stopped, Logged(stopped.nextSeq, meta, intent)).isLeft, intent)
    // The outcomes of a cell still fold, so a stop can close the cell.
    assert(evolve(stopped, Logged(stopped.nextSeq, meta, Entry.Observed("", CellOutcome.Ok, Map.empty))).isRight)
  }

  property("S5 Stop: at each state of a run that stops, evolve refuses each intent") {
    forAll(schedules) { run =>
      for s <- everyState(run) if s.stopping; probe <- probes(s) do
        probe match
          case Entry.StepStarted(_) | Entry.Acted(_, _, _) | Entry.EffectStarted(_, _, _) | _: Entry.DerivedRead |
              Entry.PromptRecorded(_) | Entry.StopRequested(_) | Entry.Unparsed(_, _) =>
            assert(evolve(s, Logged(s.nextSeq, meta, probe)).isLeft, probe)
          case _ => ()
    }
  }

  property("S6 Finish: after the entries of repair, no turn is open") {
    forAll(schedules) { run =>
      for s <- everyState(run) do
        commit(s, repair(s).map(_.entry)).life match
          case Life.InTurn(_, phase, _) => fail(s"a turn stays open in ${phase.productPrefix} after the repair")
          case _                        => ()
    }
  }

  test("Fold: an entry out of order gives EntryRefused with its seq, and foldedPrefix keeps the state before it") {
    val good = journal(turnEntries()*)
    val bad  = append(good, Vector(Entry.Ended(SessionOutcome.Parked, "done")))
    assertEquals(state(bad).left.map(_.seq), Left(good.size.toLong))
    assertEquals(foldedPrefix(bad), folded(good))
    // The entries after the first entry out of order do not count, also when they would fold.
    assertEquals(foldedPrefix(append(bad, Vector(Entry.TurnEnded(TurnOutcome.Aborted)))), folded(good))
  }

  /** The moves that a writer can make at `s` with the public transitions of `Moves`, each one as a chain from `s`. */
  private def writerMoves(s: SessionState): Vector[Vector[Move[Life]]] =
    import Moves.*
    val step   = ReleaseStep(ReleaseItem.RemoveWorktree("repo", "path"), ReleaseResult.Done)
    val single = Vector(
      s.asIdle.map(_.release(Vector.empty)),
      s.asReleasing.map(_.released(step)),
      s.asOpen.map(_.recordScope("head", clean = true)),
      s.asOpen.map(_.recordProof(proof))
    ).flatten
    val work = next(s) match
      case Next.CallPolicy(turn, _) => Vector(turn.startStep)
      case Next.RunCell(turn)       => Vector(turn.startCall("op", args), turn.startCall("spawn", args))
      case _                        => Vector.empty
    val policy = s.asPolicy.flatMap(t => Running.of(t)).toVector.flatMap { r =>
      Vector(
        r.note(Entry.DerivedRead(DerivationName.Memory, 1L)),
        r.act("why", "text", None),
        r.act("", "", Some("1")),
        r.unparsed("error", "start")
      )
    }
    val cell = s.asCell.toVector.flatMap { t =>
      t.life.phase.open.keys.toVector.flatMap(id => t.endCall(id, EffectResult.Value(args, "x")).toVector) ++
        t.observe("out", CellOutcome.Ok, Map("k" -> args)).toVector
    }
    val chains = Vector(
      s.asCell.map(_.closeCalls._1),
      s.asCell.map(_.finishCell("out", CellOutcome.Submitted(args), Map.empty)),
      s.asTurn.map(closeTurn(_, TurnOutcome.Aborted)),
      Some(repair(s))
    ).flatten.filter(_.nonEmpty)
    (single ++ work ++ policy ++ cell).map(Vector(_)) ++ chains

  property("S3 Sound writers: each move of a writer folds from its state to the state of the move") {
    forAll(schedules) { run =>
      for s <- everyState(run); chain <- writerMoves(s) do
        val last = chain.foldLeft(s) { (now, move) =>
          val folded = evolve(now, Logged(now.nextSeq, meta, move.entry))
          assertEquals(folded, Right(move.after), s"${move.entry.productPrefix} in ${now.life.productPrefix}")
          move.after
        }
        assertEquals(last.nextSeq, s.nextSeq + chain.size)
    }
  }

  property("S4 Reactions: after each decide, and after react itself, react gives nothing") {
    forAll(schedules, commands, Gen.oneOf(Source.User, Source.Harness)) { (run, command, sender) =>
      for s <- everyState(run) do
        decide(command, s, sender).foreach { entries =>
          val after = entries.foldLeft(s) { (now, entry) =>
            evolved(now, Logged(now.nextSeq, Meta(0L, sourceOf(command, sender, entry), Taint.Trusted, true), entry))
          }
          assertEquals(react(after), Vector.empty, s"$command from $sender gave $entries")
        }
        val reacted = react(s).foldLeft(s)((now, move) => evolved(now, Logged(now.nextSeq, meta, move.entry)))
        assertEquals(react(reacted), Vector.empty)
    }
  }
