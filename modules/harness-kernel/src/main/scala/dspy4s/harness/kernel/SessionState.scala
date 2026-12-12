package dspy4s.harness.kernel

import dspy4s.harness.guest.{Access, Mode, Scope, StrategyName}
import zio.blocks.schema.Schema
import zio.blocks.schema.json.Json

/** A grant that a person gave, with its lifetime (5.5). */
final case class ActiveGrant(rule: GuardRule, lifetime: GrantLifetime) derives Schema, CanEqual

/** A guest API call with an intent and no outcome (4.2). */
final case class OpenCall(op: String, args: Json) derives CanEqual

/** A job is known from the intent of its `spawn`, so a `spawn` that a stop cuts is still in the fold (10.3). `turn` is
  * the `seq` of the `TurnStarted` of its turn. `end` is the end that its host recorded with `JobEnded`. It is none
  * while the job runs, and for a job that ran when its host ended.
  */
final case class JobRecord(turn: Long, stopRequested: Boolean, end: Option[JobEnd] = None) derives Schema, CanEqual

/** Where the open turn stands, as one value (4.2). The state holds it as a `Life` and a `Phase`, and `position` gives
  * this view for a reader.
  */
enum Position derives CanEqual:
  case NoTurn
  case BeforeStep(step: Int)
  case InPolicy(step: Int)
  case InCell(step: Int, cell: Long, code: String)
  case Answered(text: String)
  case Finished(value: Json)

/** The live goal loop of a session (8.5). Only the fold makes it, and an `Activate` ends it.
  *
  * @param limit
  *   N: the most turns in a row that no message of the person starts while the loop is on
  * @param gave
  *   the turns that this session gave to the sessions that it started, since the start of the loop or the last message
  *   of the person
  * @param blocked
  *   the count of the checks in a row with the same blocker
  * @param blocker
  *   the blocker of the last check, or an empty text
  * @param last
  *   the last check of this loop
  */
final case class GoalLoop(
    limit  : Int,
    gave   : Int,
    blocked: Int,
    blocker: String,
    last   : Option[GoalCheck]
) derives CanEqual

object GoalLoop:

  /** A loop with the limit `limit` at its start. */
  def start(limit: Int): GoalLoop = GoalLoop(limit, 0, 0, "", None)

  /** The most checks in a row with the same blocker. At this count the loop ends with `Blocked` (8.5). */
  val BlockedChecks: Int = 3

/** The parts of the state that each life has (SESSION_STATE.md, 4.1). They stay after an `Ended`, so a reopen sees
  * them.
  */
final case class SessionData(
    config     : SessionConfig,
    nextSeq    : Long,
    waiting    : Int,                      // inputs that no step has seen, since the last stop
    store      : Map[String, Json],
    inputs     : Map[String, Json],        // the values of the input fields, apart from the store (5.1)
    requests   : Set[RequestId],
    lastTurn   : Long,                     // the `seq` of the last `TurnStarted`
    jobs       : Map[EffectId, JobRecord], // each `spawn` that has an intent
    unattended : Int,                      // the turns in a row that no message of the person started (8.7)
    personWaits: Boolean,                  // a message or a grant of the person came since the last `TurnStarted`
    loopEnd    : Option[LoopEnd],          // the end of the last goal loop (8.5)
    afterLoop  : Boolean                   // a goal loop ended while a message waited, and no turn started since (8.5)
) derives CanEqual

/** The parts that only an open session has (SESSION_STATE.md, 4.1). An `Ended` removes them, so a closed session has no
  * grant, no pending call and no goal loop.
  *
  * @param pending
  *   the pending calls and the journal number of the latest request for each call (5.5)
  */
final case class LiveParts(grants: Set[ActiveGrant], pending: Map[GuardRule, Long], loop: Option[GoalLoop])
    derives CanEqual:

  /** A restart removes the `Session` grants, host approvals and requests, and the goal loop (5.5, 8.5). */
  def restarted: LiveParts =
    copy(
      grants = grants.filterNot(g => g.lifetime == GrantLifetime.Session || g.rule.op == GuardRule.HostExecOp),
      pending = pending.filterNot((rule, _) => rule.op == GuardRule.HostExecOp),
      loop = None
    )

  /** The parts after the outcome `result` of the call `call`. `guarded` reads the grants after the commit of
    * `EffectStarted`, so a `Once` grant stays until the outcome, and the check of a pending call reads the grants
    * before that grant goes. A `start` with a value gave the turns of its `loop` from the pool of the loop (8.5).
    */
  def afterEffect(call: OpenCall, result: EffectResult, seq: Long): LiveParts =
    val newPending = result match
      case EffectResult.NeedsApproval(rule) if !grants.exists(_.rule.covers(rule)) => pending.updated(rule, seq)
      case _                                                                       => pending
    val newLoop = result match
      case EffectResult.Value(_, _) if call.op == startOp => loop.map(l => l.copy(gave = l.gave + loopOf(call.args)))
      case _                                              => loop
    LiveParts(grants.filterNot(usedUp(call)), newPending, newLoop)

object LiveParts:
  val empty: LiveParts = LiveParts(Set.empty, Map.empty, None)

/** The phase of an open turn (SESSION_STATE.md, 4.1). Only a cell has open calls and a count of calls.
  *
  * `InCell.cell` is the `seq` of the `Acted` of the cell, `InCell.open` holds the calls with an intent and no outcome,
  * and `InCell.lastCall` is the largest `n` of an `EffectStarted` in the cell, or -1.
  */
enum Phase derives CanEqual:
  case BeforeStep(step: Int)
  case InPolicy(step: Int)
  case InCell(step: Int, cell: Long, code: String, open: Map[EffectId, OpenCall], lastCall: Int)
  case Answered(text: String)
  case Finished(value: Json)

/** Where the session stands (SESSION_STATE.md, 4.1). Each case holds only the data that has a meaning in it: a closed
  * session has no live parts, a release has no turn, and only a turn has a phase and a stop request.
  */
enum Life derives CanEqual:
  case Closed
  case Idle(live: LiveParts)
  case Releasing(live: LiveParts)
  case InTurn[+P <: Phase](live: LiveParts, phase: P, stopping: Boolean)

  /** The live parts, or none for a closed session. */
  def liveParts: Option[LiveParts] =
    this match
      case Closed             => None
      case Idle(live)         => Some(live)
      case Releasing(live)    => Some(live)
      case InTurn(live, _, _) => Some(live)

/** The lives of an open session. */
type OpenLife = Life.Idle | Life.Releasing | Life.InTurn[Phase]

/** The lives that take a message, a grant and the start of a goal loop: not a release (8.7). */
type Accepting = Life.Idle | Life.InTurn[Phase]

/** The lives in which an `Activated` can come: a start, a reopen, or a restart. */
type Activatable = Life.Closed.type | Life.Idle | Life.Releasing

/** The phases from which a `TurnEnded` can come: each phase apart from a cell. */
type Endable = Phase.BeforeStep | Phase.InPolicy | Phase.Answered | Phase.Finished

/** A state whose life has the type `L` (SESSION_STATE.md, 4.1). The state of a session is `At[Life]`, and a function
  * that needs a given life or phase asks for it, for example `At[Life.Idle]` or `TurnAt[Phase.InCell]`. The methods
  * give the fields of the flat state that came before, for the readers.
  */
final case class At[+L <: Life](common: SessionData, life: L) derives CanEqual:

  def config: SessionConfig                = common.config
  def nextSeq: Long                        = common.nextSeq
  def waiting: Int                         = common.waiting
  def store: Map[String, Json]             = common.store
  def inputs: Map[String, Json]            = common.inputs
  def requests: Set[RequestId]             = common.requests
  def lastTurn: Long                       = common.lastTurn
  def jobs: Map[EffectId, JobRecord]       = common.jobs
  def unattended: Int                      = common.unattended
  def personWaits: Boolean                 = common.personWaits
  def loopEnd: Option[LoopEnd]             = common.loopEnd
  def afterLoop: Boolean                   = common.afterLoop
  def closed: Boolean                      = life == Life.Closed
  def grants: Set[ActiveGrant]             = life.liveParts.fold(Set.empty)(_.grants)
  def pending: Set[GuardRule]              = pendingNumbers.keySet
  def pendingNumbers: Map[GuardRule, Long] = life.liveParts.fold(Map.empty)(_.pending)
  def loop: Option[GoalLoop]               = life.liveParts.flatMap(_.loop)

  def releasing: Boolean =
    life match
      case Life.Releasing(_) => true
      case _                 => false

  def stopping: Boolean =
    life match
      case Life.InTurn(_, _, stopping) => stopping
      case _                           => false

  /** The calls of the open cell with an intent and no outcome. */
  def open: Map[EffectId, OpenCall] =
    life match
      case Life.InTurn(_, cell: Phase.InCell, _) => cell.open
      case _                                     => Map.empty

  /** The largest `n` of an `EffectStarted` in the open cell, or -1. */
  def lastCall: Int =
    life match
      case Life.InTurn(_, cell: Phase.InCell, _) => cell.lastCall
      case _                                     => -1

  def position: Position =
    life match
      case Life.InTurn(_, phase, _) => phase match
          case Phase.BeforeStep(step)               => Position.BeforeStep(step)
          case Phase.InPolicy(step)                 => Position.InPolicy(step)
          case Phase.InCell(step, cell, code, _, _) => Position.InCell(step, cell, code)
          case Phase.Answered(text)                 => Position.Answered(text)
          case Phase.Finished(value)                => Position.Finished(value)
      case _ => Position.NoTurn

  // The state in a given life or phase, for a writer that makes a move (SESSION_STATE.md, 4.6).

  def asIdle: Option[At[Life.Idle]] =
    life match
      case l: Life.Idle => Some(At(common, l))
      case _            => None

  def asReleasing: Option[At[Life.Releasing]] =
    life match
      case l: Life.Releasing => Some(At(common, l))
      case _                 => None

  def asOpen: Option[At[OpenLife]] =
    life match
      case l: OpenLife => Some(At(common, l))
      case _           => None

  def asTurn: Option[TurnAt[Phase]] =
    life match
      case Life.InTurn(live, phase, stopping) => Some(At(common, Life.InTurn(live, phase, stopping)))
      case _                                  => None

  def asPolicy: Option[TurnAt[Phase.InPolicy]] =
    life match
      case Life.InTurn(live, phase: Phase.InPolicy, stopping) => Some(At(common, Life.InTurn(live, phase, stopping)))
      case _                                                  => None

  def asCell: Option[TurnAt[Phase.InCell]] =
    life match
      case Life.InTurn(live, phase: Phase.InCell, stopping) => Some(At(common, Life.InTurn(live, phase, stopping)))
      case _                                                => None

/** The state of a session: a fold of its journal (4.2). */
type SessionState = At[Life]

/** A turn at the phase `P`. */
type TurnAt[+P <: Phase] = At[Life.InTurn[P]]

object SessionState:

  /** The default limit of the turns in a row that no message of the person starts (8.7), and the limit of an older
    * host, whose facts have no limit (`SessionConfig.unattendedLimit`). At the limit, a message from another session,
    * the harness or a job waits in the journal, and no turn starts until the person writes. So two sessions cannot send
    * messages to each other with no end, and the start of a host does not go on with them.
    */
  val UnattendedTurns: Int = TurnLimit.DefaultTurns

  /** The limit of a goal loop that `/goal on` gives with no number (8.5). */
  val LoopTurns: Int = 50

  /** The state before the first entry: a closed session with no turn. The first entry of a journal is an `Activated`
    * with the real configuration, so nothing reads this one. It has the least authority.
    */
  lazy val initial: SessionState =
    val none  = Mode(Access.None, Access.None, Access.None, Access.None, Access.None, Access.None, Access.None)
    val unset = SessionConfig(
      TurnKind.Chat,
      0,
      none,
      none,
      StrategyName.Window,
      Scope.Scratch(""),
      Owner.Cell,
      Guard.allowAll,
      "",
      ModelChoice("", Map.empty),
      None,
      Set.empty
    )
    val common = SessionData(
      unset,
      nextSeq = 0L,
      waiting = 0,
      store = Map.empty,
      inputs = Map.empty,
      requests = Set.empty,
      lastTurn = -1L,
      jobs = Map.empty,
      unattended = 0,
      personWaits = false,
      loopEnd = None,
      afterLoop = false
    )
    At(common, Life.Closed)

/** A turn with no stop request at the phase `P` (SESSION_STATE.md, 4.3). Only `Running.of` makes one, so each intent
  * needs a turn that does not stop (the law Stop of 4.7).
  */
final class Running[+P <: Phase] private (val turn: TurnAt[P])

object Running:
  def of[P <: Phase](turn: TurnAt[P]): Option[Running[P]] = Option.when(!turn.life.stopping)(new Running(turn))

/** A legal transition (SESSION_STATE.md, 4.3): the `seq` of its entry, the entry, and the state after it. Only the
  * kernel makes one, so an entry of a move is legal at the state from which the move came.
  */
final case class Move[+L <: Life] private (seq: Long, entry: Entry, after: At[L])

object Move:
  private[kernel] def of[L <: Life](before: SessionState, entry: Entry, after: At[L]): Move[L] =
    Move(before.common.nextSeq, entry, after)

/** An entry that the state does not take: the journal is not a word of the language of 4.1 (SESSION_STATE.md, 4.5).
  * `life` is the life before the entry.
  */
final case class EntryRefused(seq: Long, entry: Entry, life: Life) derives CanEqual:

  /** The refusal in words, for an error of a host or a client. */
  def words: String = s"the entry $seq (${entry.productPrefix}) cannot come in the life ${lifeWords(life)}"

private def lifeWords(life: Life): String =
  life match
    case Life.InTurn(_, phase, stopping) => s"InTurn(${phase.productPrefix}${if stopping then ", stopping" else ""})"
    case other                           => other.productPrefix

/** True for a `Once` grant that the call uses up. */
private def usedUp(call: OpenCall)(grant: ActiveGrant): Boolean =
  grant.lifetime == GrantLifetime.Once && grant.rule.matches(call.op, call.args)
