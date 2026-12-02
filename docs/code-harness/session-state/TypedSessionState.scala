package dspy4s.harness.kernel.typed

// A sketch for docs/code-harness/SESSION_STATE.md. It is not part of the build. It compiles against the classes of
// harness-kernel, and CheckJournals.scala folds the local journals with it.

import dspy4s.harness.kernel
import dspy4s.harness.kernel.{
  ActiveGrant,
  CellOutcome,
  EffectId,
  EffectResult,
  Entry,
  GoalCheck,
  GoalLoop,
  GrantLifetime,
  GuardRule,
  JobEnd,
  JobRecord,
  JobSelector,
  Logged,
  LoopEnd,
  ModelChoice,
  OpenCall,
  Position,
  Rejection,
  ReleaseItem,
  ReleaseStep,
  RequestId,
  SessionConfig,
  SessionOutcome,
  Source,
  TurnLimit,
  TurnOutcome,
  Versions,
  afterCheck,
  loopOf,
  startOp
}
import zio.blocks.schema.json.Json

// ---- 1. The state ----

/** The parts of the state that each life has. They stay after an `Ended`, so a reopen sees them. */
final case class Common(
    config     : SessionConfig,
    nextSeq    : Long,
    waiting    : Int, // inputs that no step has seen, since the last stop
    store      : Map[String, Json],
    inputs     : Map[String, Json],
    requests   : Set[RequestId],
    lastTurn   : Long, // the `seq` of the last `TurnStarted`
    jobs       : Map[EffectId, JobRecord],
    unattended : Int,
    personWaits: Boolean,
    loopEnd    : Option[LoopEnd],
    afterLoop  : Boolean
) derives CanEqual

/** The parts that only an open session has. An `Ended` removes them, so a closed session has no grant and no loop. */
final case class Live(grants: Set[ActiveGrant], pending: Set[GuardRule], loop: Option[GoalLoop]) derives CanEqual:

  /** A restart removes the `Session` grants and the goal loop (5.5, 8.5). */
  def restarted: Live = copy(grants = grants.filterNot(_.lifetime == GrantLifetime.Session), loop = None)

  /** The outcome `result` of the call `call`. The check of a pending call reads the grants before the `Once` grant goes.
    */
  def afterEffect(call: OpenCall, result: EffectResult): Live =
    val newPending = result match
      case EffectResult.NeedsApproval(rule) if !grants.exists(_.rule.covers(rule)) => pending + rule
      case _                                                                     => pending
    val newLoop = result match
      case EffectResult.Value(_, _) if call.op == startOp => loop.map(l => l.copy(gave = l.gave + loopOf(call.args)))
      case _                                              => loop
    Live(grants.filterNot(usedUp(call)), newPending, newLoop)

object Live:
  val empty: Live = Live(Set.empty, Set.empty, None)

/** The phase of an open turn. Only a cell has open calls and a count of calls. */
enum Phase derives CanEqual:
  case BeforeStep(step: Int)
  case InPolicy(step: Int)
  case InCell(step: Int, cell: Long, code: String, open: Map[EffectId, OpenCall], lastCall: Int)
  case Answered(text: String)
  case Finished(value: Json)

/** Where the session stands. Each case holds only the data that has a meaning in it. */
enum Life derives CanEqual:
  case Closed
  case Idle(live: Live)
  case Releasing(live: Live)
  case InTurn[+P <: Phase](live: Live, phase: P, stopping: Boolean)

/** The lives of an open session. */
type Open = Life.Idle | Life.Releasing | Life.InTurn[Phase]

/** The lives that take a message, a grant and the start of a goal loop: not a release (8.7). */
type Accepting = Life.Idle | Life.InTurn[Phase]

/** The lives in which an `Activated` can come: a start, a reopen, or a restart. */
type Activatable = Life.Closed.type | Life.Idle | Life.Releasing

/** The phases from which a `TurnEnded` can come: each phase apart from a cell. */
type Endable = Phase.BeforeStep | Phase.InPolicy | Phase.Answered | Phase.Finished

/** A state whose life has the type `L`. The state of a session is `At[Life]`. */
final case class At[+L <: Life](common: Common, life: L):

  // The old fields as methods, for the readers.
  def config: SessionConfig = common.config
  def nextSeq: Long         = common.nextSeq
  def closed: Boolean       = life == Life.Closed

  def open: Map[EffectId, OpenCall] = life match
    case Life.InTurn(_, cell: Phase.InCell, _) => cell.open
    case _                                     => Map.empty

  def position: Position = life match
    case Life.InTurn(_, phase, _) =>
      phase match
        case Phase.BeforeStep(step)               => Position.BeforeStep(step)
        case Phase.InPolicy(step)                 => Position.InPolicy(step)
        case Phase.InCell(step, cell, code, _, _) => Position.InCell(step, cell, code)
        case Phase.Answered(text)                 => Position.Answered(text)
        case Phase.Finished(value)                => Position.Finished(value)
    case _ => Position.NoTurn

type SessionState = At[Life]

/** A turn at the phase `P`. */
type Turn[+P <: Phase] = At[Life.InTurn[P]]

object SessionState:

  /** The state before the first entry: a closed session with the configuration of least authority. */
  val initial: SessionState =
    val old = kernel.SessionState.initial
    At(Common(old.config, 0L, 0, Map.empty, Map.empty, Set.empty, -1L, Map.empty, 0, false, None, false), Life.Closed)

// ---- 2. The transitions ----

/** A turn with no stop request at the phase `P`. Only `Running.of` makes one, so each intent needs a turn that does
  * not stop (the law Stop of 4.7).
  */
final class Running[+P <: Phase] private (val turn: Turn[P])

object Running:
  def of[P <: Phase](turn: Turn[P]): Option[Running[P]] = Option.when(!turn.life.stopping)(new Running(turn))

/** A legal transition: the `seq` of its entry, the entry, and the state after it. Only the kernel makes one, so each
  * entry that a writer commits is legal at the state from which the writer made it.
  */
final case class Move[+L <: Life] private (seq: Long, entry: Entry, after: At[L])

object Move:
  private[typed] def of[L <: Life](before: At[Life], entry: Entry, after: At[L]): Move[L] =
    Move(before.common.nextSeq, entry, after)

/** The common part after one more entry. */
private def stepped(c: Common): Common = c.copy(nextSeq = c.nextSeq + 1)

private def turnAt[P <: Phase](c: Common, live: Live, phase: P, stopping: Boolean): Turn[P] =
  At(c, Life.InTurn(live, phase, stopping))

extension (s: At[Activatable])
  def activate(versions: Versions, config: SessionConfig): Move[Life.Idle | Life.Releasing] =
    val life: Life.Idle | Life.Releasing = s.life match
      case Life.Closed          => Life.Idle(Live.empty)
      case Life.Idle(live)      => Life.Idle(live.restarted)
      case Life.Releasing(live) => Life.Releasing(live.restarted)
    Move.of(s, Entry.Activated(versions, config), At(stepped(s.common).copy(config = config), life))

extension (s: At[Life.Idle])
  def release(plan: Vector[ReleaseItem]): Move[Life.Releasing] =
    Move.of(s, Entry.Releasing(plan), At(stepped(s.common), Life.Releasing(s.life.live)))

  def startTurn: Move[Life.InTurn[Phase.BeforeStep]] =
    // A turn that the person starts sets the unattended count to 0 and fills the pool of the loop (8.5, 8.7).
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
    Move.of(s, Entry.TurnStarted, turnAt(common, live.copy(pending = Set.empty, loop = loop), Phase.BeforeStep(0), false))

  def checkGoal(check: GoalCheck): Option[Move[Life.Idle]] =
    s.life.live.loop.map { loop =>
      Move.of(s, Entry.GoalChecked(check), At(stepped(s.common), Life.Idle(s.life.live.copy(loop = Some(afterCheck(loop, check))))))
    }

extension (s: At[Life.Releasing])
  def released(step: ReleaseStep): Move[Life.Releasing] = Move.of(s, Entry.Released(step), At(stepped(s.common), s.life))

extension (s: At[Life.Idle | Life.Releasing])
  def end(outcome: SessionOutcome, reason: String): Move[Life.Closed.type] =
    val common = stepped(s.common).copy(jobs = marked(s.common, JobSelector.All))
    Move.of(s, Entry.Ended(outcome, reason), At[Life.Closed.type](common, Life.Closed))

extension (r: Running[Phase.BeforeStep])
  def startStep: Move[Life.InTurn[Phase.InPolicy]] =
    val t    = r.turn
    val step = t.life.phase.step
    Move.of(t, Entry.StepStarted(step), turnAt(stepped(t.common).copy(waiting = 0), t.life.live, Phase.InPolicy(step), false))

extension (r: Running[Phase.InPolicy])
  /** The read of the derived data and the record of the prompt change no part of the state (7.2, choice 3). */
  def note(entry: Entry.DerivedRead | Entry.PromptRecorded): Move[Life.InTurn[Phase.InPolicy]] =
    Move.of(r.turn, entry, At(stepped(r.turn.common), r.turn.life))

  def act(reasoning: String, text: String, code: Option[String]): Move[Life.InTurn[Phase.InCell | Phase.Answered]] =
    val t    = r.turn
    val step = t.life.phase.step
    val phase: Phase.InCell | Phase.Answered = code match
      case Some(source) => Phase.InCell(step, t.common.nextSeq, source, Map.empty, -1)
      case None         => Phase.Answered(text)
    Move.of(t, Entry.Acted(reasoning, text, code), turnAt(stepped(t.common), t.life.live, phase, false))

extension (r: Running[Phase.InCell])
  /** The kernel gives the call its id, so the ids of a cell grow by one (4.5). */
  def startCall(op: String, args: Json): Move[Life.InTurn[Phase.InCell]] =
    val t    = r.turn
    val cell = t.life.phase
    val id   = EffectId(cell.cell, cell.lastCall + 1)
    val jobs =
      if op == spawnOp then t.common.jobs + (id -> JobRecord(t.common.lastTurn, stopRequested = false)) else t.common.jobs
    val phase = cell.copy(open = cell.open + (id -> OpenCall(op, args)), lastCall = id.n)
    Move.of(t, Entry.EffectStarted(id, op, args), turnAt(stepped(t.common).copy(jobs = jobs), t.life.live, phase, false))

extension (t: Turn[Phase.InCell])
  /** None for a call that is not open: a late outcome after a stop adds nothing. */
  def endCall(id: EffectId, result: EffectResult): Option[Move[Life.InTurn[Phase.InCell]]] =
    val cell = t.life.phase
    cell.open.get(id).map { call =>
      val live = t.life.live.afterEffect(call, result)
      Move.of(t, Entry.EffectDone(id, result), turnAt(stepped(t.common), live, cell.copy(open = cell.open - id), t.life.stopping))
    }

  /** None while a call is open. */
  def observe(
      output : String,
      outcome: CellOutcome,
      writes : Map[String, Json]
  ): Option[Move[Life.InTurn[Phase.BeforeStep | Phase.Finished]]] =
    val cell = t.life.phase
    Option.when(cell.open.isEmpty) {
      val phase: Phase.BeforeStep | Phase.Finished = outcome match
        case CellOutcome.Submitted(value) => Phase.Finished(value)
        case _                            => Phase.BeforeStep(cell.step + 1)
      val common = stepped(t.common).copy(store = t.common.store ++ writes)
      Move.of(t, Entry.Observed(output, outcome, writes), turnAt(common, t.life.live, phase, t.life.stopping))
    }

extension [P <: Phase](r: Running[P])
  def stop(reason: String): Move[Life.InTurn[P]] =
    val t = r.turn
    Move.of(t, Entry.StopRequested(reason), turnAt(stepped(t.common).copy(waiting = 0), t.life.live, t.life.phase, true))

extension (t: Turn[Endable])
  def endTurn(outcome: TurnOutcome): Move[Life.Idle] =
    val live = t.life.live
    val kept = live.copy(grants = live.grants.filterNot(_.lifetime == GrantLifetime.Turn))
    Move.of(t, Entry.TurnEnded(outcome), At(stepped(t.common), Life.Idle(kept)))

extension [L <: Accepting](s: At[L])
  def input(request: RequestId, text: String, values: Map[String, Json], from: Source): Move[L] =
    val c = s.common
    val common = stepped(c).copy(
      requests = c.requests + request,
      waiting = c.waiting + 1,
      inputs = c.inputs ++ values,
      personWaits = c.personWaits || from == Source.User
    )
    Move.of(s, Entry.Input(request, text, values), At(common, s.life))

  def grant(request: RequestId, rule: GuardRule, lifetime: GrantLifetime): Move[Accepting] =
    val live    = liveOf(s.life)
    val granted = live.copy(grants = live.grants + ActiveGrant(rule, lifetime), pending = live.pending.filterNot(rule.covers))
    val common  = stepped(s.common).copy(requests = s.common.requests + request, personWaits = true)
    Move.of(s, Entry.Granted(request, rule, lifetime), At(common, accepting(s.life, granted)))

  def startLoop(limit: Int): Move[Accepting] =
    val live   = liveOf(s.life).copy(loop = Some(GoalLoop.start(limit)))
    val common = stepped(s.common).copy(unattended = 0, afterLoop = false)
    Move.of(s, Entry.GoalLoopStarted(limit), At(common, accepting(s.life, live)))

extension [L <: Open](s: At[L])
  def changeModel(model: ModelChoice): Move[L] =
    Move.of(s, Entry.ModelChanged(model), At(stepped(s.common).copy(config = s.common.config.copy(model = model)), s.life))

  def changeGoal(goal: String): Move[L] =
    Move.of(s, Entry.GoalChanged(goal), At(stepped(s.common).copy(config = s.common.config.copy(goal = Some(goal))), s.life))

  def endJob(job: EffectId, end: JobEnd): Move[L] =
    val jobs = s.common.jobs.updatedWith(job)(_.map(_.copy(end = Some(end))))
    Move.of(s, Entry.JobEnded(job, end), At(stepped(s.common).copy(jobs = jobs), s.life))

  def stopJobs(which: JobSelector, reason: String): Move[L] =
    Move.of(s, Entry.JobsStopRequested(which, reason), At(stepped(s.common).copy(jobs = marked(s.common, which)), s.life))

  def recordScope(head: String, clean: Boolean): Move[L] =
    Move.of(s, Entry.ScopeRecorded(head, clean), At(stepped(s.common), s.life))

  /** None with no loop. A message that waits then waits for the person (8.5). */
  def endLoop(end: LoopEnd): Option[Move[Open]] =
    val live = liveOf(s.life)
    live.loop.map { _ =>
      val common = stepped(s.common).copy(loopEnd = Some(end), afterLoop = s.common.waiting > 0)
      Move.of(s, Entry.GoalLoopEnded(end), At(common, withLive(s.life, live.copy(loop = None))))
    }

private def liveOf(life: Open): Live = life match
  case Life.Idle(live)         => live
  case Life.Releasing(live)    => live
  case Life.InTurn(live, _, _) => live

private def withLive(life: Open, live: Live): Open = life match
  case Life.Idle(_)                   => Life.Idle(live)
  case Life.Releasing(_)              => Life.Releasing(live)
  case Life.InTurn(_, phase, stopping) => Life.InTurn(live, phase, stopping)

private def accepting(life: Accepting, live: Live): Accepting = life match
  case Life.Idle(_)                   => Life.Idle(live)
  case Life.InTurn(_, phase, stopping) => Life.InTurn(live, phase, stopping)

// ---- 3. The fold: one router to the transitions ----

/** An entry that the state does not accept, so the journal is not a word of the language of 4.1. */
final case class OutOfOrder(seq: Long, entry: Entry, life: Life) derives CanEqual

/** The only place where the state of a journal changes (4.2). It sends each entry to its transition, and it refuses an
  * entry that no transition makes. The entry gets the `seq` of its row.
  */
def evolve(s: SessionState, logged: Logged): Either[OutOfOrder, SessionState] =
  val c = s.common.copy(nextSeq = logged.seq)
  val move: Option[Move[Life]] = (s.life, logged.entry) match
    case (l: Activatable, Entry.Activated(v, config))        => Some(At[Activatable](c, l).activate(v, config))
    case (l: Life.Idle, Entry.Releasing(plan))                 => Some(At(c, l).release(plan))
    case (l: Life.Releasing, Entry.Released(step))             => Some(At(c, l).released(step))
    case (l: (Life.Idle | Life.Releasing), Entry.Ended(o, why)) => Some(At(c, l).end(o, why))
    case (l: Life.Idle, Entry.TurnStarted)                     => Some(At(c, l).startTurn)
    case (Life.InTurn(live, p: Phase.BeforeStep, st), Entry.StepStarted(_)) =>
      Running.of(turnAt(c, live, p, st)).map(_.startStep)
    case (Life.InTurn(live, p: Phase.InPolicy, st), e: (Entry.DerivedRead | Entry.PromptRecorded)) =>
      Running.of(turnAt(c, live, p, st)).map(_.note(e))
    case (Life.InTurn(live, p: Phase.InPolicy, st), Entry.Acted(reasoning, text, code)) =>
      Running.of(turnAt(c, live, p, st)).map(_.act(reasoning, text, code))
    case (Life.InTurn(live, p: Phase.InCell, st), Entry.EffectStarted(_, op, args)) =>
      Running.of(turnAt(c, live, p, st)).map(_.startCall(op, args))
    case (Life.InTurn(live, p: Phase.InCell, st), Entry.EffectDone(id, result)) => turnAt(c, live, p, st).endCall(id, result)
    case (Life.InTurn(live, p: Phase.InCell, st), Entry.Observed(output, outcome, writes)) =>
      turnAt(c, live, p, st).observe(output, outcome, writes)
    case (Life.InTurn(live, p, st), Entry.StopRequested(reason))   => Running.of(turnAt(c, live, p, st)).map(_.stop(reason))
    case (Life.InTurn(live, p: Endable, st), Entry.TurnEnded(outcome)) => Some(turnAt(c, live, p, st).endTurn(outcome))
    case (l: Accepting, Entry.Input(request, text, values)) =>
      Some(At(c, l).input(request, text, values, logged.meta.source))
    case (l: Accepting, Entry.Granted(request, rule, lifetime)) => Some(At(c, l).grant(request, rule, lifetime))
    case (l: Accepting, Entry.GoalLoopStarted(limit))         => Some(At(c, l).startLoop(limit))
    case (l: Life.Idle, Entry.GoalChecked(check))             => At(c, l).checkGoal(check)
    case (l: Open, Entry.ModelChanged(model))                 => Some(At(c, l).changeModel(model))
    case (l: Open, Entry.GoalChanged(goal))                   => Some(At(c, l).changeGoal(goal))
    case (l: Open, Entry.JobEnded(job, end))                  => Some(At(c, l).endJob(job, end))
    case (l: Open, Entry.JobsStopRequested(which, reason))    => Some(At(c, l).stopJobs(which, reason))
    case (l: Open, Entry.ScopeRecorded(head, clean))          => Some(At(c, l).recordScope(head, clean))
    case (l: Open, Entry.GoalLoopEnded(end))                  => At(c, l).endLoop(end)
    case _                                                    => None
  // A transition computes some data of its entry (the step, the id of a call). The entry on disk must have the same data.
  move.filter(_.entry == logged.entry).map(_.after).toRight(OutOfOrder(logged.seq, logged.entry, s.life))

/** The state after a journal, or the first entry out of order. A prefix still folds to the same state. */
def state(journal: Vector[Logged]): Either[OutOfOrder, SessionState] =
  journal.foldLeft[Either[OutOfOrder, SessionState]](Right(SessionState.initial))((s, logged) => s.flatMap(evolve(_, logged)))

// ---- 4. The write side: typed work, one rule for the reactions, and a command ----

/** The next piece of work (4.3). Each case holds the typed state that its transitions need. */
enum Work:
  case Wait
  case CallPolicy(turn: Running[Phase.BeforeStep], mustAnswer: Boolean)
  case RunCell(turn: Running[Phase.InCell])
  case End(turn: Turn[Phase], outcome: TurnOutcome)
  case CheckGoal(idle: At[Life.Idle], goal: String, blocker: String)

def work(s: SessionState): Work =
  val limit = s.config.steps
  s.life match
    case Life.InTurn(live, phase, true) => Work.End(turnAt(s.common, live, phase, true), TurnOutcome.Aborted)
    case Life.InTurn(live, p: Phase.BeforeStep, false) =>
      val ready = Running.of(turnAt(s.common, live, p, false))
      if p.step < limit then ready.fold(Work.Wait)(Work.CallPolicy(_, mustAnswer = false))
      else if p.step == limit && s.config.kind == kernel.TurnKind.Chat then ready.fold(Work.Wait)(Work.CallPolicy(_, mustAnswer = true))
      else Work.End(turnAt(s.common, live, p, false), TurnOutcome.Exhausted)
    case Life.InTurn(live, p: Phase.InCell, false) =>
      if p.step >= limit then Work.End(turnAt(s.common, live, p, false), TurnOutcome.Exhausted)
      else Running.of(turnAt(s.common, live, p, false)).fold(Work.Wait)(Work.RunCell(_))
    case Life.InTurn(live, p: Phase.Answered, false) => Work.End(turnAt(s.common, live, p, false), TurnOutcome.Replied(p.text))
    case Life.InTurn(live, p: Phase.Finished, false) => Work.End(turnAt(s.common, live, p, false), TurnOutcome.Submitted(p.value))
    case l: Life.Idle =>
      (s.config.goal, l.live.loop) match
        case (Some(goal), Some(loop)) if goalDue(s, l) => Work.CheckGoal(At(s.common, l), goal, loop.blocker)
        case _                                        => Work.Wait
    case _ => Work.Wait

/** The end of a turn from each phase: an unknown outcome for each open call and a failed cell, then `TurnEnded`. */
def finish(t: Turn[Phase], outcome: TurnOutcome): Vector[Move[Life]] =
  t.life.phase match
    case cell: Phase.InCell =>
      val start = turnAt(t.common, t.life.live, cell, t.life.stopping)
      val ids   = cell.open.keys.toVector.sortBy(id => (id.cell, id.n))
      val (closed, last) = ids.foldLeft((Vector.empty[Move[Life]], start)) { case ((moves, now), id) =>
        now.endCall(id, EffectResult.Unknown).fold((moves, now))(m => (moves :+ m, m.after))
      }
      last.observe("", CellOutcome.Failed("the cell did not complete"), Map.empty) match
        case Some(observed) => (closed :+ observed) :+ observed.after.endTurn(outcome)
        case None           => closed
    case p: Endable => Vector(turnAt(t.common, t.life.live, p, t.life.stopping).endTurn(outcome))

/** The entries that the state alone asks for (step 2): the end of a goal loop with no goal at its limit, then the start
  * of a turn for a message that waits and is not held. `decide` adds them after the moves of each command.
  */
def react(s: SessionState): Vector[Move[Life]] =
  s.life match
    case l: Life.Idle =>
      val atLimit = l.live.loop.exists(loop => s.config.goal.isEmpty && used(s) >= loop.limit)
      val ended   = if atLimit then At(s.common, l).endLoop(LoopEnd.Limit) else None
      val now     = ended.fold(s)(_.after)
      ended.toVector ++ starts(now)
    case _ => Vector.empty

private def starts(s: SessionState): Vector[Move[Life]] =
  s.life match
    case l: Life.Idle if s.common.waiting > 0 && !held(s) => Vector(At(s.common, l).startTurn)
    case _                                                => Vector.empty

/** A message that waits must wait for the person (8.7). */
def held(s: SessionState): Boolean =
  val loop  = Open.unapply(s.life).flatMap(_.loop)
  val limit = loop.fold(s.config.unattendedLimit)(l => TurnLimit.AtMost(l.limit))
  !s.common.personWaits && (s.common.afterLoop || (limit match
    case TurnLimit.AtMost(turns) => used(s) >= turns
    case TurnLimit.NoLimit       => false))

private def used(s: SessionState): Int = s.common.unattended + Open.unapply(s.life).flatMap(_.loop).fold(0)(_.gave)

private def goalDue(s: SessionState, l: Life.Idle): Boolean =
  l.live.loop.isDefined && s.config.goal.nonEmpty && l.live.pending.isEmpty && (s.common.waiting == 0 || held(s))

/** One command, as a sketch of `decide`: its moves, then `react`. */
def send(
    s      : SessionState,
    request: RequestId,
    text   : String,
    values : Map[String, Json],
    from   : Source
): Either[Rejection, Vector[Move[Life]]] =
  if s.common.requests(request) then Right(Vector.empty)
  else
    s.life match
      case Life.Closed       => Left(Rejection.SessionClosed)
      case _: Life.Releasing => Left(Rejection.Releasing)
      case l: Accepting =>
        val m = At(s.common, l).input(request, text, values, from)
        Right(m +: react(m.after))

/** The live part of an open session. */
object Open:
  def unapply(life: Life): Option[Live] = life match
    case l: Open => Some(liveOf(l))
    case _       => None

// ---- Helpers ----

private val spawnOp = "spawn"

private def marked(c: Common, which: JobSelector): Map[EffectId, JobRecord] =
  c.jobs.map { (id, job) =>
    val covered = which match
      case JobSelector.One(target) => id == target
      case JobSelector.OfLastTurn  => job.turn == c.lastTurn
      case JobSelector.All         => true
    id -> (if covered then job.copy(stopRequested = true) else job)
  }

private def usedUp(call: OpenCall)(grant: ActiveGrant): Boolean =
  grant.lifetime == GrantLifetime.Once && grant.rule.matches(call.op, call.args)
