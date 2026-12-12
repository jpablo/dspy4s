package dspy4s.harness.kernel

import dspy4s.harness.guest.StrategyName
import zio.blocks.schema.json.Json

/** The transitions of the session state (SESSION_STATE.md, 4.3 and 4.4). Each one is a function on the state that
  * permits it, and it gives a `Move`: the entry and the state after it. `evolve` sends each entry of a journal to its
  * transition, so the fold and the writers use one table.
  *
  * The transitions that a `Commit` can give are public: a writer of the harness makes its entries with them. The others
  * come only from `decide` and `react`, so they are `private[kernel]`. A writer imports `Moves.*`.
  */
object Moves:

  extension (r: Running[Phase.BeforeStep])
    /** The step that the call to the policy starts. */
    def step: Int = r.turn.life.phase.step

  extension (r: Running[Phase.InCell])
    /** The `seq` of the `Acted` of the cell. */
    def cell: Long = r.turn.life.phase.cell

    /** The code of the cell. */
    def code: String = r.turn.life.phase.code

  /** The common part after one more entry. */
  private[kernel] def stepped(c: SessionData): SessionData = c.copy(nextSeq = c.nextSeq + 1)

  private[kernel] def turnState[P <: Phase](c: SessionData, live: LiveParts, phase: P, stopping: Boolean): TurnAt[P] =
    At(c, Life.InTurn(live, phase, stopping))

  extension (s: At[Activatable])
    /** A start, a reopen or a restart. A restart removes the `Session` grants and the goal loop (5.5, 8.5), and a
      * release goes on.
      */
    private[kernel] def activate(versions: Versions, config: SessionConfig): Move[Life.Idle | Life.Releasing] =
      val life: Life.Idle | Life.Releasing = s.life match
        case Life.Closed          => Life.Idle(LiveParts.empty)
        case Life.Idle(live)      => Life.Idle(live.restarted)
        case Life.Releasing(live) => Life.Releasing(live.restarted)
      Move.of(s, Entry.Activated(versions, config), At(stepped(s.common).copy(config = config), life))

  extension (s: At[Life.Idle])
    def release(plan: Vector[ReleaseItem]): Move[Life.Releasing] =
      Move.of(s, Entry.Releasing(plan), At(stepped(s.common), Life.Releasing(s.life.live)))

    /** A new turn closes the old questions: the model asks again if it still needs the call. A turn that a message or a
      * grant of the person starts sets the count of the unattended turns to 0, and each other turn adds 1 (8.7). Such a
      * turn also fills the pool of the loop again: the turns that the session gave go to 0 (8.5).
      */
    private[kernel] def startTurn: Move[Life.InTurn[Phase.BeforeStep]] =
      val c      = s.common
      val live   = s.life.live
      val person = c.personWaits
      val loop   = if person then live.loop.map(_.copy(gave = 0)) else live.loop
      val common = stepped(c).copy(
        lastTurn = c.nextSeq,
        unattended = if person then 0 else c.unattended + 1,
        personWaits = false,
        afterLoop = false
      )
      Move.of(
        s,
        Entry.TurnStarted,
        turnState(common, live.copy(pending = Map.empty, loop = loop), Phase.BeforeStep(0), false)
      )

    /** None with no loop. */
    private[kernel] def checkGoal(check: GoalCheck): Option[Move[Life.Idle]] =
      s.life.live.loop.map { loop =>
        val live = s.life.live.copy(loop = Some(afterCheck(loop, check)))
        Move.of(s, Entry.GoalChecked(check), At(stepped(s.common), Life.Idle(live)))
      }

  extension (s: At[Life.Releasing])
    def released(step: ReleaseStep): Move[Life.Releasing] =
      Move.of(s, Entry.Released(step), At(stepped(s.common), s.life))

  extension (s: At[Life.Idle | Life.Releasing])
    /** The end closes a release too, so a session that opens again takes messages. */
    private[kernel] def end(outcome: SessionOutcome, reason: String): Move[Life.Closed.type] =
      val common = stepped(s.common).copy(jobs = marked(s.common, JobSelector.All))
      Move.of(s, Entry.Ended(outcome, reason), At[Life.Closed.type](common, Life.Closed))

  extension (r: Running[Phase.BeforeStep])
    def startStep: Move[Life.InTurn[Phase.InPolicy]] =
      val t    = r.turn
      val step = t.life.phase.step
      val now  = stepped(t.common).copy(waiting = 0)
      Move.of(t, Entry.StepStarted(step), turnState(now, t.life.live, Phase.InPolicy(step), false))

  extension (r: Running[Phase.InPolicy])
    /** The read of the derived data, the record of a prompt, the record of an overflow and the record of a count change
      * no part of the state (7.2, choice 3; CODE_HARNESS_CONTEXT.md, 8.1, rule 8, and 8.5).
      */
    def note(
        entry: Entry.DerivedRead | Entry.PromptRecorded | Entry.Overflowed | Entry.Counted
    ): Move[Life.InTurn[Phase.InPolicy]] =
      Move.of(r.turn, entry, At(stepped(r.turn.common), r.turn.life))

    /** Each cell counts its own calls, so `lastCall` starts again. */
    def act(
        reasoning: String,
        text     : String,
        code     : Option[String]
    ): Move[Life.InTurn[Phase.InCell | Phase.Answered]] =
      val t                                    = r.turn
      val step                                 = t.life.phase.step
      val phase: Phase.InCell | Phase.Answered = code match
        case Some(source) => Phase.InCell(step, t.common.nextSeq, source, Map.empty, -1)
        case None         => Phase.Answered(text)
      Move.of(t, Entry.Acted(reasoning, text, code), turnState(stepped(t.common), t.life.live, phase, false))

    /** A reply that did not parse is the result of its step (CODE_HARNESS_DESIGN.md, 9): no cell runs, and the turn
      * goes to the next step, so the failed step counts toward the step limit.
      */
    def unparsed(error: String, start: String): Move[Life.InTurn[Phase.BeforeStep]] =
      val t                       = r.turn
      val later: Phase.BeforeStep = Phase.BeforeStep(t.life.phase.step + 1)
      Move.of(t, Entry.Unparsed(error, start), turnState(stepped(t.common), t.life.live, later, false))

    /** True when `next` gives no call to the policy after this step (9): the step `steps` of a chat, and the step
      * `steps - 1` of a program call. A reply that does not parse at the last step ends the turn `Failed`.
      */
    def lastStep: Boolean = !callsPolicy(r.turn.config, r.turn.life.phase.step + 1)

  extension (r: Running[Phase.InCell])
    /** The kernel gives the call its id: the cell, and the `n` after the `n` of each call that the cell started (4.5).
      * A second intent with the id of an open effect would replace the first, and a replay answers each call by its id.
      */
    def startCall(op: String, args: Json): Move[Life.InTurn[Phase.InCell]] =
      val t    = r.turn
      val cell = t.life.phase
      val id   = EffectId(cell.cell, cell.lastCall + 1)
      val jobs =
        if op == spawnOp then t.common.jobs + (id -> JobRecord(t.common.lastTurn, stopRequested = false))
        else t.common.jobs
      val phase = cell.copy(open = cell.open + (id -> OpenCall(op, args)), lastCall = id.n)
      Move.of(
        t,
        Entry.EffectStarted(id, op, args),
        turnState(stepped(t.common).copy(jobs = jobs), t.life.live, phase, false)
      )

  extension (m: Move[Life.InTurn[Phase.InCell]])
    /** The id of the call of a move of `startCall`, or of the last call of the cell after another move in it. */
    def callId: EffectId = EffectId(m.after.life.phase.cell, m.after.life.phase.lastCall)

  extension (t: TurnAt[Phase.InCell])
    /** None for a call that is not open: a late outcome after a stop adds nothing. */
    def endCall(id: EffectId, result: EffectResult): Option[Move[Life.InTurn[Phase.InCell]]] =
      val cell = t.life.phase
      cell.open.get(id).map { call =>
        val live  = t.life.live.afterEffect(call, result, t.nextSeq)
        val phase = cell.copy(open = cell.open - id)
        Move.of(t, Entry.EffectDone(id, result), turnState(stepped(t.common), live, phase, t.life.stopping))
      }

    /** None while a call is open. A cell that submits finishes the turn, and each other outcome goes to the next step.
      */
    def observe(
        output : String,
        outcome: CellOutcome,
        writes : Map[String, Json]
    ): Option[Move[Life.InTurn[Phase.BeforeStep | Phase.Finished]]] =
      Option.when(t.life.phase.open.isEmpty)(observed(t, output, outcome, writes))

    /** An `EffectDone(Unknown)` for each open call, in the order of the ids, and the cell after them. A stop or a crash
      * can leave calls open, and nothing runs a call with an unknown outcome again (4.4).
      */
    def closeCalls: (Vector[Move[Life]], TurnAt[Phase.InCell]) =
      val ids = t.life.phase.open.keys.toVector.sortBy(id => (id.cell, id.n))
      ids.foldLeft((Vector.empty[Move[Life]], t)) { case ((moves, now), id) =>
        now.endCall(id, EffectResult.Unknown).fold((moves, now))(m => (moves :+ m, m.after))
      }

    /** The end of a cell: `closeCalls`, then the `Observed` of the cell. */
    def finishCell(output: String, outcome: CellOutcome, writes: Map[String, Json]): Vector[Move[Life]] =
      val (closed, last) = t.closeCalls
      closed :+ observed(last, output, outcome, writes)

  /** The `Observed` of a cell with no open call. */
  private def observed(
      t      : TurnAt[Phase.InCell],
      output : String,
      outcome: CellOutcome,
      writes : Map[String, Json]
  ): Move[Life.InTurn[Phase.BeforeStep | Phase.Finished]] =
    val cell                                     = t.life.phase
    val phase: Phase.BeforeStep | Phase.Finished = outcome match
      case CellOutcome.Submitted(value) => Phase.Finished(value)
      case _                            => Phase.BeforeStep(cell.step + 1)
    val common = stepped(t.common).copy(store = t.common.store ++ writes)
    Move.of(t, Entry.Observed(output, outcome, writes), turnState(common, t.life.live, phase, t.life.stopping))

  /** The end of the turn `t` with `outcome` (4.4): from a cell `finishCell` with a failure first, then `TurnEnded`. A
    * stop and a crash close a turn with the same entries.
    */
  def closeTurn(t: TurnAt[Phase], outcome: TurnOutcome): Vector[Move[Life]] =
    t.life.phase match
      case cell: Phase.InCell =>
        val (closed, last) = turnState(t.common, t.life.live, cell, t.life.stopping).closeCalls
        val failed         = observed(last, "", CellOutcome.Failed("the cell did not complete"), Map.empty)
        (closed :+ failed) :+ failed.after.endTurn(outcome)
      case phase: Endable => Vector(turnState(t.common, t.life.live, phase, t.life.stopping).endTurn(outcome))

  /** The reads of the derived data and the records of a prompt of one step, in order. A note changes no part of the
    * state apart from the `seq`, so each note after the first one comes from a turn that does not stop either.
    */
  def notes(r: Running[Phase.InPolicy], entries: Vector[Entry.DerivedRead | Entry.PromptRecorded]): Vector[Move[Life]] =
    entries
      .foldLeft((Vector.empty[Move[Life]], r.turn)) { case ((moves, now), entry) =>
        val m = Move.of(now, entry, At(stepped(now.common), now.life))
        (moves :+ m, m.after)
      }
      ._1

  extension [P <: Phase](r: Running[P])
    /** A stop clears the inputs that wait. */
    private[kernel] def stop(reason: String): Move[Life.InTurn[P]] =
      val t = r.turn
      Move.of(
        t,
        Entry.StopRequested(reason),
        turnState(stepped(t.common).copy(waiting = 0), t.life.live, t.life.phase, true)
      )

  extension (t: TurnAt[Endable])
    /** The end of a turn removes the `Turn` grants. */
    def endTurn(outcome: TurnOutcome): Move[Life.Idle] =
      val live = t.life.live
      val kept = live.copy(grants = live.grants.filterNot(_.lifetime == GrantLifetime.Turn))
      Move.of(t, Entry.TurnEnded(outcome), At(stepped(t.common), Life.Idle(kept)))

  extension [L <: Accepting](s: At[L])
    private[kernel] def input(request: RequestId, text: String, values: Map[String, Json], from: Source): Move[L] =
      val c      = s.common
      val common = stepped(c).copy(
        requests = c.requests + request,
        waiting = c.waiting + 1,
        inputs = c.inputs ++ values,
        personWaits = c.personWaits || from == Source.User
      )
      Move.of(s, Entry.Input(request, text, values, from), At(common, s.life))

    /** Only a client of the person sends `Grant` (5.5). */
    private[kernel] def grant(request: RequestId, rule: GuardRule, lifetime: GrantLifetime): Move[Accepting] =
      val live    = liveOf(s.life)
      val granted =
        live.copy(
          grants = live.grants + ActiveGrant(rule, lifetime),
          pending = live.pending.filterNot((call, _) => rule.covers(call))
        )
      val common = stepped(s.common).copy(requests = s.common.requests + request, personWaits = true)
      Move.of(s, Entry.Granted(request, rule, lifetime), At(common, accepting(s.life, granted)))

    private[kernel] def startLoop(limit: Int): Move[Accepting] =
      val live   = liveOf(s.life).copy(loop = Some(GoalLoop.start(limit)))
      val common = stepped(s.common).copy(unattended = 0, afterLoop = false)
      Move.of(s, Entry.GoalLoopStarted(limit), At(common, accepting(s.life, live)))

  extension [L <: OpenLife](s: At[L])
    private[kernel] def changeModel(model: ModelChoice): Move[L] =
      val common = stepped(s.common).copy(config = s.common.config.withModel(model))
      Move.of(s, Entry.ModelChanged(model), At(common, s.life))

    private[kernel] def changeStrategy(strategy: StrategyName): Move[L] =
      val common = stepped(s.common).copy(config = s.common.config.withStrategy(strategy))
      Move.of(s, Entry.StrategyChanged(strategy), At(common, s.life))

    private[kernel] def changeGoal(goal: String): Move[L] =
      val common = stepped(s.common).copy(config = s.common.config.copy(goal = Some(goal)))
      Move.of(s, Entry.GoalChanged(goal), At(common, s.life))

    /** The end of a job that the state does not have changes no job. A stop mark stays with the end. */
    private[kernel] def endJob(job: EffectId, end: JobEnd): Move[L] =
      val jobs = s.common.jobs.updatedWith(job)(_.map(_.copy(end = Some(end))))
      Move.of(s, Entry.JobEnded(job, end), At(stepped(s.common).copy(jobs = jobs), s.life))

    private[kernel] def stopJobs(which: JobSelector, reason: String): Move[L] =
      val common = stepped(s.common).copy(jobs = marked(s.common, which))
      Move.of(s, Entry.JobsStopRequested(which, reason), At(common, s.life))

    def recordScope(head: String, clean: Boolean): Move[L] =
      Move.of(s, Entry.ScopeRecorded(head, clean), At(stepped(s.common), s.life))

    /** A proof of native reasoning (docs/code-harness/PROVIDERS.md, 15.2). It changes no part of the state. */
    def recordProof(proof: ReasoningProof): Move[L] =
      Move.of(s, Entry.ReasoningProved(proof), At(stepped(s.common), s.life))

    /** None with no loop. The end of a loop starts no turn by itself: a message that waits then waits for the person
      * (8.5).
      */
    private[kernel] def endLoop(end: LoopEnd): Option[Move[OpenLife]] =
      val live = liveOf(s.life)
      live.loop.map { _ =>
        val common = stepped(s.common).copy(loopEnd = Some(end), afterLoop = s.common.waiting > 0)
        Move.of(s, Entry.GoalLoopEnded(end), At(common, withLive(s.life, live.copy(loop = None))))
      }

  private[kernel] def liveOf(life: OpenLife): LiveParts =
    life match
      case Life.Idle(live)         => live
      case Life.Releasing(live)    => live
      case Life.InTurn(live, _, _) => live

  private[kernel] def withLive(life: OpenLife, live: LiveParts): OpenLife =
    life match
      case Life.Idle(_)                    => Life.Idle(live)
      case Life.Releasing(_)               => Life.Releasing(live)
      case Life.InTurn(_, phase, stopping) => Life.InTurn(live, phase, stopping)

  private def accepting(life: Accepting, live: LiveParts): Accepting =
    life match
      case Life.Idle(_)                    => Life.Idle(live)
      case Life.InTurn(_, phase, stopping) => Life.InTurn(live, phase, stopping)

  /** The operation that starts a job (10.3). */
  private val spawnOp = "spawn"

  /** The jobs with a mark on each job that `which` covers. `OfLastTurn` covers the jobs of the last `TurnStarted`. */
  private def marked(c: SessionData, which: JobSelector): Map[EffectId, JobRecord] =
    c.jobs.map { (id, job) =>
      val covered = which match
        case JobSelector.One(target) => id == target
        case JobSelector.OfLastTurn  => job.turn == c.lastTurn
        case JobSelector.All         => true
      id -> (if covered then job.copy(stopRequested = true) else job)
    }
