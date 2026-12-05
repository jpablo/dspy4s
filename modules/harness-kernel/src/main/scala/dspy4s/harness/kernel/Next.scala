package dspy4s.harness.kernel

/** The next piece of work of a session (4.3). Each case holds the typed state that its work needs, so the worker makes
  * its moves with the transitions of `Moves` (SESSION_STATE.md, 4.6).
  */
enum Next derives CanEqual:

  /** No open turn, or an effect is in progress. */
  case Wait

  /** A call to the policy for the step of `turn`. */
  case CallPolicy(turn: Running[Phase.BeforeStep], mustAnswer: Boolean)

  /** The run of the cell of `turn`. */
  case RunCell(turn: Running[Phase.InCell])

  /** The end of `turn` with `outcome`, with `Moves.closeTurn`. */
  case End(turn: TurnAt[Phase], outcome: TurnOutcome)

  /** The check of the goal after a turn (8.5): the goal, and the blocker of the last check or an empty text. */
  case CheckGoal(idle: At[Life.Idle], goal: String, blocker: String)

/** What comes next, from the state alone (4.3). So a session is an unfold of work and a fold of results. */
def next(s: SessionState): Next =
  val limit = s.config.steps
  s.life match
    case Life.InTurn(live, phase, true)  => Next.End(At(s.common, Life.InTurn(live, phase, true)), TurnOutcome.Aborted)
    case Life.InTurn(live, phase, false) =>
      def ended(outcome: TurnOutcome): Next = Next.End(At(s.common, Life.InTurn(live, phase, false)), outcome)
      phase match
        case p: Phase.BeforeStep if callsPolicy(s.config, p.step) =>
          Running.of(At(s.common, Life.InTurn(live, p, false))).fold(Next.Wait)(Next.CallPolicy(_, p.step == limit))
        case Phase.BeforeStep(_)                => ended(TurnOutcome.Exhausted)
        case p: Phase.InCell if p.step >= limit => ended(TurnOutcome.Exhausted)
        case p: Phase.InCell                    => Running.of(At(s.common, Life.InTurn(live, p, false))).fold(Next.Wait)(Next.RunCell(_))
        case Phase.Answered(text)               => ended(TurnOutcome.Replied(text))
        case Phase.Finished(value)              => ended(TurnOutcome.Submitted(value))
        case Phase.InPolicy(_)                  => Next.Wait
    case l: Life.Idle => checkOrWait(At(s.common, l))
    case _            => Next.Wait

/** True when `next` calls the policy before the step `step` (4.3): a chat has the steps 0 to `steps`, and the last one
  * must answer. A program call has the steps 0 to `steps - 1`.
  */
private[kernel] def callsPolicy(config: SessionConfig, step: Int): Boolean =
  step < config.steps || (step == config.steps && config.kind == TurnKind.Chat)

/** With no open turn: the check of the goal when it is due (8.5), else `Wait`. */
private def checkOrWait(s: At[Life.Idle]): Next =
  (s.config.goal, s.loop) match
    case (Some(goal), Some(loop)) if goalCheckDue(s) => Next.CheckGoal(s, goal, loop.blocker)
    case _                                           => Next.Wait
