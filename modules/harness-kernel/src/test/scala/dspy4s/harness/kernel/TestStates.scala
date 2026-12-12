package dspy4s.harness.kernel

import Moves.*
import munit.{Assertions, Location}
import zio.blocks.schema.json.Json

/** Helpers for the laws of each harness module (SESSION_STATE.md, step 1). The harness, host and CLI tests use them
  * too, through the test dependency on this module.
  */
object TestStates:

  /** The state of `journal`. The journal of a test must fold, so an entry out of order fails the test. */
  def folded(journal: Vector[Logged])(using Location): SessionState =
    state(journal).fold(e => Assertions.fail(s"the journal does not fold: ${e.words}"), identity)

  /** The state after `logged`, which must fold. */
  def evolved(s: SessionState, logged: Logged)(using Location): SessionState =
    evolve(s, logged).fold(e => Assertions.fail(s"the entry does not fold: ${e.words}"), identity)

  /** The state of the fork of `prefix`, which must fold. */
  def forkedOf(prefix: Vector[Logged])(using Location): SessionState =
    forked(prefix).fold(e => Assertions.fail(s"the prefix does not fold: ${e.words}"), identity)

  /** The move of `entry` at `s` (`checkedMove`), which must fit. */
  def moveOf(s: SessionState, entry: Entry)(using Location): Move[Life] =
    checkedMove(s, entry).fold(e => Assertions.fail(s"the entry does not fit: ${e.words}"), identity)

  /** The moves of `entries` from `s`, each one at the state after the one before it. They must fit. */
  def movesOf(s: SessionState, entries: Entry*)(using Location): Vector[Move[Life]] =
    checkedMoves(s, entries.toVector).fold(e => Assertions.fail(s"the entries do not fit: ${e.words}"), identity)

  /** The `Commit` of `entries` from `s`. The entries must fit at `s`. */
  def commitOf(s: SessionState, entries: Entry*)(using Location): Command = Command.Commit(movesOf(s, entries*))

  /** The next piece of work as plain values, so a law can compare it with `assertEquals`. */
  enum Plan derives CanEqual:
    case Wait
    case CallPolicy(step: Int, mustAnswer: Boolean)
    case RunCell(cell: Long, code: String)
    case End(outcome: TurnOutcome)
    case CheckGoal(goal: String, blocker: String)

  /** `next(s)` as a `Plan`. */
  def nextPlan(s: SessionState): Plan =
    next(s) match
      case Next.Wait                         => Plan.Wait
      case Next.CallPolicy(turn, mustAnswer) => Plan.CallPolicy(turn.step, mustAnswer)
      case Next.RunCell(turn)                => Plan.RunCell(turn.cell, turn.code)
      case Next.End(_, outcome)              => Plan.End(outcome)
      case Next.CheckGoal(_, goal, blocker)  => Plan.CheckGoal(goal, blocker)

  extension (s: SessionState)

    /** The state with some fields of the flat state that came before changed, for a test that builds a state by hand. A
      * combination that no journal makes fails the test: for example a closed session with a pending call, a release
      * with a turn, or open calls outside a cell.
      */
    def edit(
        config     : SessionConfig            = s.config,
        nextSeq    : Long                     = s.nextSeq,
        position   : Position                 = s.position,
        stopping   : Boolean                  = s.stopping,
        closed     : Boolean                  = s.closed,
        waiting    : Int                      = s.waiting,
        open       : Map[EffectId, OpenCall]  = s.open,
        lastCall   : Int                      = s.lastCall,
        store      : Map[String, Json]        = s.store,
        inputs     : Map[String, Json]        = s.inputs,
        requests   : Set[RequestId]           = s.requests,
        grants     : Set[ActiveGrant]         = s.grants,
        pending    : Set[GuardRule]           = s.pending,
        lastTurn   : Long                     = s.lastTurn,
        jobs       : Map[EffectId, JobRecord] = s.jobs,
        releasing  : Boolean                  = s.releasing,
        unattended : Int                      = s.unattended,
        personWaits: Boolean                  = s.personWaits,
        loop       : Option[GoalLoop]         = s.loop,
        loopEnd    : Option[LoopEnd]          = s.loopEnd,
        afterLoop  : Boolean                  = s.afterLoop
    )(using Location): SessionState =
      val common = SessionData(
        config,
        nextSeq,
        waiting,
        store,
        inputs,
        requests,
        lastTurn,
        jobs,
        unattended,
        personWaits,
        loopEnd,
        afterLoop
      )
      val pendingByRule                  = pending.iterator.map(rule => rule -> s.pendingNumbers.getOrElse(rule, -1L)).toMap
      val live                           = LiveParts(grants, pendingByRule, loop)
      def invalid(why : String): Nothing = Assertions.fail(s"no journal makes this state: $why")
      def noCalls(life: Life): Life      = if open.nonEmpty then invalid("open calls outside a cell") else life
      val noTurn                         = position == Position.NoTurn && !stopping
      val life: Life                     =
        if closed then
          if !noTurn || releasing || live != LiveParts.empty then
            invalid("a closed session has no turn, no release, no grant, no pending call and no goal loop")
          else noCalls(Life.Closed)
        else if releasing then if noTurn then noCalls(Life.Releasing(live)) else invalid("a release has no turn")
        else
          position match
            case Position.NoTurn                   => if stopping then invalid("a stop needs a turn") else noCalls(Life.Idle(live))
            case Position.BeforeStep(step)         => noCalls(Life.InTurn(live, Phase.BeforeStep(step), stopping))
            case Position.InPolicy(step)           => noCalls(Life.InTurn(live, Phase.InPolicy(step), stopping))
            case Position.InCell(step, cell, code) =>
              Life.InTurn(live, Phase.InCell(step, cell, code, open, lastCall), stopping)
            case Position.Answered(text)  => noCalls(Life.InTurn(live, Phase.Answered(text), stopping))
            case Position.Finished(value) => noCalls(Life.InTurn(live, Phase.Finished(value), stopping))
      At(common, life)
