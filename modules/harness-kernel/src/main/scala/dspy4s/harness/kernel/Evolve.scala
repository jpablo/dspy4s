package dspy4s.harness.kernel

/** The fold of a journal (4.2, SESSION_STATE.md 4.5): the router `evolve`, the folds of a journal, and the check of a
  * raw entry at runtime. The types are in `SessionState.scala`, and the transitions in `Moves.scala`.
  */

/** The only place where state changes (4.2). Pure, and partial: it sends each entry to its transition, and it refuses
  * an entry that no transition makes. The entry gets the `seq` of its row, so a gap in the `seq` numbers changes
  * nothing.
  */
def evolve(s: SessionState, logged: Logged): Either[EntryRefused, SessionState] = routed(s, logged).map(_.after)

/** The move of the transition of `logged` at `s`, or `EntryRefused` (SESSION_STATE.md, 4.5). */
private[kernel] def routed(s: SessionState, logged: Logged): Either[EntryRefused, Move[Life]] =
  import Moves.*
  val c                        = s.common.copy(nextSeq = logged.seq)
  val move: Option[Move[Life]] = (s.life, logged.entry) match
    case (l: Activatable, Entry.Activated(v, config))           => Some(At[Activatable](c, l).activate(v, config))
    case (l: Life.Idle, Entry.Releasing(plan))                  => Some(At(c, l).release(plan))
    case (l: Life.Releasing, Entry.Released(step))              => Some(At(c, l).released(step))
    case (l: (Life.Idle | Life.Releasing), Entry.Ended(o, why)) =>
      Some(At[Life.Idle | Life.Releasing](c, l).end(o, why))
    case (l: Life.Idle, Entry.TurnStarted)                                  => Some(At(c, l).startTurn)
    case (Life.InTurn(live, p: Phase.BeforeStep, st), Entry.StepStarted(_)) =>
      Running.of(turnState(c, live, p, st)).map(_.startStep)
    case (
          Life.InTurn(live, p: Phase.InPolicy, st),
          e: (Entry.DerivedRead | Entry.PromptRecorded | Entry.Overflowed | Entry.Counted)
        ) => Running.of(turnState(c, live, p, st)).map(_.note(e))
    case (Life.InTurn(live, p: Phase.InPolicy, st), Entry.Acted(reasoning, text, code)) =>
      Running.of(turnState(c, live, p, st)).map(_.act(reasoning, text, code))
    case (Life.InTurn(live, p: Phase.InPolicy, st), Entry.Unparsed(error, start)) =>
      Running.of(turnState(c, live, p, st)).map(_.unparsed(error, start))
    case (Life.InTurn(live, p: Phase.InCell, st), Entry.EffectStarted(_, op, args)) =>
      Running.of(turnState(c, live, p, st)).map(_.startCall(op, args))
    case (Life.InTurn(live, p: Phase.InCell, st), Entry.EffectDone(id, result)) =>
      turnState(c, live, p, st).endCall(id, result)
    case (Life.InTurn(live, p: Phase.InCell, st), Entry.Observed(output, outcome, writes)) =>
      turnState(c, live, p, st).observe(output, outcome, writes)
    case (Life.InTurn(live, p, st), Entry.StopRequested(reason)) =>
      Running.of(turnState(c, live, p, st)).map(_.stop(reason))
    case (Life.InTurn(live, p: Endable, st), Entry.TurnEnded(outcome)) =>
      Some(turnState(c, live, p, st).endTurn(outcome))
    case (l: Accepting, Entry.Input(request, text, values, from)) =>
      Some(At[Accepting](c, l).input(request, text, values, from))
    case (l: Accepting, Entry.Granted(request, rule, lifetime)) =>
      Some(At[Accepting](c, l).grant(request, rule, lifetime))
    case (l: Accepting, Entry.GoalLoopStarted(limit))       => Some(At[Accepting](c, l).startLoop(limit))
    case (l: Life.Idle, Entry.GoalChecked(check))           => At(c, l).checkGoal(check)
    case (l: OpenLife, Entry.ModelChanged(model))           => Some(At[OpenLife](c, l).changeModel(model))
    case (l: OpenLife, Entry.StrategyChanged(strategy))     => Some(At[OpenLife](c, l).changeStrategy(strategy))
    case (l: OpenLife, Entry.GoalChanged(goal))             => Some(At[OpenLife](c, l).changeGoal(goal))
    case (l: OpenLife, Entry.JobEnded(job, end))            => Some(At[OpenLife](c, l).endJob(job, end))
    case (l: OpenLife, Entry.JobsStopRequested(which, why)) => Some(At[OpenLife](c, l).stopJobs(which, why))
    case (l: OpenLife, Entry.ScopeRecorded(head, clean))    => Some(At[OpenLife](c, l).recordScope(head, clean))
    case (l: OpenLife, Entry.ReasoningProved(proof))        => Some(At[OpenLife](c, l).recordProof(proof))
    case (l: OpenLife, Entry.GoalLoopEnded(end))            => At[OpenLife](c, l).endLoop(end)
    case _                                                  => None
  // A transition computes some data of its entry: the step, and the id of a call. The entry on disk must have the same.
  move.filter(_.entry == logged.entry).toRight(EntryRefused(logged.seq, logged.entry, s.life))

/** The state after a journal: `journal.foldLeft(SessionState.initial)(evolve)` in `Either` (4.2). A prefix folds to the
  * same state, and the fold of the rest goes on from it.
  */
def state(journal: Vector[Logged]): Either[EntryRefused, SessionState] =
  journal.foldLeft[Either[EntryRefused, SessionState]](Right(SessionState.initial))((s, logged) =>
    s.flatMap(evolve(_, logged))
  )

/** The state after the longest prefix of `journal` that folds. Only a reader that shows the state uses it, for example
  * a status line, a note or a row of the catalog. A writer, and a host that opens a session, use `state`, which refuses
  * a journal with an entry out of order.
  */
def foldedPrefix(journal: Vector[Logged]): SessionState =
  journal.iterator
    .scanLeft[Either[EntryRefused, SessionState]](Right(SessionState.initial))((s, logged) =>
      s.flatMap(evolve(_, logged))
    )
    .takeWhile(_.isRight)
    .foldLeft(SessionState.initial)((last, now) => now.getOrElse(last))

/** The state of a journal fork at the end of a prefix of its parent (5.5). It has no grants, no pending calls, no jobs
  * and no goal loop (8.5), and it keeps the inputs.
  */
def forked(prefix: Vector[Logged]): Either[EntryRefused, SessionState] =
  state(prefix).map { s =>
    val life = s.life match
      case open: OpenLife => Moves.withLive(open, LiveParts.empty)
      case closed         => closed
    At(s.common.copy(jobs = Map.empty), life)
  }

/** The move of `entry` at `s`, when a `Commit` can give the entry and `s` takes it. The writers of the harness make
  * their moves with the transitions of `Moves`, so the compiler checks them. This check at runtime serves the tests,
  * and a tool that reads an entry from a text.
  */
def checkedMove(s: SessionState, entry: Entry): Either[EntryRefused, Move[Life]] =
  if committable(entry) then routed(s, Logged(s.nextSeq, harnessMeta, entry))
  else Left(EntryRefused(s.nextSeq, entry, s.life))

/** The moves of `entries` from `s`, each one from the state after the one before it. */
def checkedMoves(s: SessionState, entries: Vector[Entry]): Either[EntryRefused, Vector[Move[Life]]] =
  entries
    .foldLeft[Either[EntryRefused, (Vector[Move[Life]], SessionState)]](Right((Vector.empty, s))) { (folded, entry) =>
      folded.flatMap((moves, now) => checkedMove(now, entry).map(m => (moves :+ m, m.after)))
    }
    .map(_._1)

/** The entries that a `Commit` can give. Each other entry comes only from its own command (4.5). */
private[kernel] def committable(entry: Entry): Boolean =
  entry match
    case Entry.ScopeRecorded(_, _) | Entry.Releasing(_) | Entry.Released(_) | Entry.StepStarted(_) |
        Entry.Acted(_, _, _) | Entry.DerivedRead(_, _, _) | Entry.PromptRecorded(_) | Entry.EffectStarted(_, _, _) |
        Entry.EffectDone(_, _) | Entry.Observed(_, _, _) | Entry.TurnEnded(_) | Entry.ReasoningProved(_) |
        Entry.Overflowed(_) | Entry.Counted(_) => true
    // A reply that did not parse is the outcome of the call to the policy, as an `Acted` is (9).
    case Entry.Unparsed(_, _) => true
    case _                    => false

/** The meta of an entry whose source the fold does not read. */
private[kernel] val harnessMeta: Meta = Meta(0L, Source.Harness, Taint.Trusted, required = true)
