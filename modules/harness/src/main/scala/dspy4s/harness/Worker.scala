package dspy4s.harness

import dspy4s.harness.kernel.{CellOutcome, Command, GoalCheck, Life, Logged, Move, Next, Rejection, Running}
import dspy4s.harness.kernel.{SessionState, Source, TurnOutcome, next}
import dspy4s.harness.kernel.Moves.*
import zio.blocks.schema.json.Json

import scala.annotation.tailrec
import scala.util.Try

/** The reply of the policy for one step (CODE_HARNESS_DESIGN.md, 4.6): the thought, the text, and the code of a cell,
  * if any.
  */
final case class PolicyReply(reasoning: String, text: String, code: Option[String]) derives CanEqual

/** A reply of the policy that did not parse (CODE_HARNESS_DESIGN.md, 9): the message of the parse error, and the start
  * of the reply, cut and with no white space at its two ends. It is the result of its step, and no cell runs.
  */
final case class UnparsedReply(error: String, start: String) derives CanEqual:

  /** The error text of a turn that fails at its last step: the message, and the start of the reply when it is not
    * empty.
    */
  def failure: String = if start.isEmpty then error else s"${error.stripSuffix(".")}. The start of the reply: $start"

/** The result of one cell (4.6). `writes` holds the store writes of a cell that completed. A cell that did not complete
  * has no writes (6).
  */
final case class CellResult(output: String, outcome: CellOutcome, writes: Map[String, Json]) derives CanEqual

/** The effects of a turn (4.6). A test gives a script, and a harness gives its policy leaf and a REPL.
  *
  * A proposal for the review: the design gives `callPolicy` the state after `StepStarted`. The policy of a harness
  * reads the log of the journal, so `callPolicy` takes only `mustAnswer`.
  */
trait TurnEffects:
  def callPolicy(mustAnswer: Boolean): Either[String | UnparsedReply, PolicyReply]
  def runCell(cell         : Long, code: String): CellResult

  /** The answer of the `goal` leaf about `goal` after the last turn, with `blocker`, the blocker of the last check
    * (8.5). Effects with no leaf give an error, so the check counts as failed.
    */
  def checkGoal(goal: String, blocker: String): Either[String, GoalCheck] =
    val _ = (goal, blocker)
    Left("this session has no goal leaf")

/** A journal (4.6): the committed entries and their fold. `run` commits the entries that `decide` gives for a command.
  *
  * A proposal for the review: the design gives `run(command)` with no sender, and no `log`. The sender gives the source
  * of each entry through `sourceOf`, so the `Acted` of a step comes from the policy. A strategy reads the log (7).
  */
trait Journal:
  def state: SessionState
  def log: Vector[Logged]
  def run(command: Command, sender: Source): Either[Rejection, SessionState]

  /** A commit of the harness: moves that a writer made with the transitions of `Moves` (SESSION_STATE.md, 4.6). The
    * journal checks each entry again at its state now, because the state can change after the read of the writer.
    */
  final def commit(moves: Move[Life]*): Either[Rejection, SessionState] =
    run(Command.Commit(moves.toVector), Source.Harness)

/** Runs the open turn to its end (4.6), and gives the state at `Next.Wait`. The worker holds no decision: `next` says
  * what comes, and the journal holds each result.
  *
  *   - `CallPolicy`: `StepStarted`, then the `Acted` of the reply from the policy. The policy runs only when the
  *     journal accepts the `StepStarted`. A reply that did not parse gives `Unparsed` in place of the `Acted`, so the
  *     next step comes (9). At the last step (`Moves.lastStep`) it ends the turn with `TurnEnded(Failed)`, as a failed
  *     call does, apart from a call that fails during a stop: then `next` ends the turn `Aborted`.
  *   - `RunCell`: the cell, then `finishCell`: `EffectDone(Unknown)` for each effect that a stop left open, and
  *     `Observed`.
  *   - `End`: the moves of `closeTurn`.
  *   - `CheckGoal`: the answer of `checkGoal` as `RecordGoalCheck` (8.5). A failed check, also one that throws, gives
  *     the answer of `GoalLeaf.failed`, so three failed checks end the loop as blocked. The journal must accept the
  *     check, else `drive` throws, because a new round would ask the leaf again.
  *
  * An exception of `effects` goes on to the caller, and the turn stays open, as after a crash. The next `Activate`
  * repairs it (4.4).
  *
  * A stop can come between the read of the state and a commit, so the journal can refuse a `StepStarted` or an `Acted`.
  * Then the next round reads the stop, and `next` ends the turn. The journal must accept the entries after a cell and
  * at the end of a turn. When it refuses them, `drive` throws, because a new round would run the cell again.
  */
@tailrec
def drive(journal: Journal, effects: TurnEffects): SessionState =
  val current = journal.state
  next(current) match
    case Next.Wait                         => current
    case Next.CallPolicy(turn, mustAnswer) =>
      val started = turn.startStep
      journal.commit(started).foreach { _ =>
        // The turn after `StepStarted` has no stop request, so it is `Running`. The journal checks the `Acted` and the
        // end at its state after the call.
        val asked = started.after
        effects.callPolicy(mustAnswer) match
          case Right(reply) => Running.of(asked).foreach { r =>
              journal.run(Command.Commit(Vector(r.act(reply.reasoning, reply.text, reply.code))), Source.Policy): Unit
            }
          // A reply that did not parse is the result of its step, and the next step tells the model (9). At the last step,
          // it ends the turn. The journal refuses the entry in a turn that stops, and the stop ends the turn `Aborted`.
          case Left(unparsed: UnparsedReply) => Running.of(asked).filterNot(_.lastStep) match
              case Some(r) =>
                journal.run(Command.Commit(Vector(r.unparsed(unparsed.error, unparsed.start))), Source.Policy): Unit
              case None => if !journal.state.stopping then
                  journal.commit(asked.endTurn(TurnOutcome.Failed(unparsed.failure))): Unit
          // A call that a stop cut fails, and the stop ends the turn `Aborted` in the next round (10.3).
          case Left(error: String) =>
            if !journal.state.stopping then journal.commit(asked.endTurn(TurnOutcome.Failed(error))): Unit
      }
      drive(journal, effects)
    case Next.RunCell(turn) =>
      val result = effects.runCell(turn.cell, turn.code)
      // A stop can leave effects open. The outcome of the cell comes from the cell, and each open effect gets Unknown.
      journal.state.asCell match
        case Some(cell) =>
          accepted(journal.commit(cell.finishCell(result.output, result.outcome, result.writes)*), "the cell")
        case None => throw IllegalStateException("the journal has no open cell after the run of the cell")
      drive(journal, effects)
    case Next.End(turn, outcome) =>
      accepted(journal.commit(closeTurn(turn, outcome)*), "the end of the turn")
      drive(journal, effects)
    case Next.CheckGoal(_, goal, blocker) =>
      // An exception of the leaf is a failed check, so a leaf that always throws ends the loop as blocked.
      val asked =
        Try(effects.checkGoal(goal, blocker)).toEither.left.map(e => Option(e.getMessage).getOrElse(e.toString))
      val check = asked.flatten.fold(GoalLeaf.failed(_, blocker), identity)
      accepted(journal.run(Command.RecordGoalCheck(check), Source.Harness), "the goal check")
      drive(journal, effects)

/** Throws when the journal refused entries that the worker must commit. The message gives the refusal in words
  * (`Rejection.words`).
  */
private def accepted(result: Either[Rejection, SessionState], what: String): Unit =
  result.left.foreach { rejection =>
    throw IllegalStateException(s"the journal refused the entries of $what: ${rejection.words}")
  }
