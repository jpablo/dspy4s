package dspy4s.harness.kernel

import TestStates.*

import munit.ScalaCheckSuite
import org.scalacheck.Prop.forAll
import zio.blocks.schema.json.Json

import Fixtures.*
import Schedules.*

/** The rules of `next` (4.3), and the law Stop of 4.7. */
class NextLaws extends ScalaCheckSuite:

  private def after(entries: Entry*): SessionState = folded(journal((turnEntries() ++ entries)*))

  test("Next rules: with no open turn, next waits") {
    assertEquals(nextPlan(idle), Plan.Wait)
  }

  test("Next rules: before a step under the step limit, next calls the policy") {
    assertEquals(nextPlan(inTurn), Plan.CallPolicy(0, mustAnswer = false))
  }

  test("Next rules: a chat turn at the step limit gets one more policy call, which must answer") {
    assertEquals(nextPlan(folded(journal(turnEntries(config(steps = 0))*))), Plan.CallPolicy(0, mustAnswer = true))
  }

  test("Next rules: a program call at the step limit ends with Exhausted") {
    val program = folded(journal(turnEntries(config(kind = TurnKind.Program, steps = 0))*))
    assertEquals(nextPlan(program), Plan.End(TurnOutcome.Exhausted))
  }

  test("Next rules: the harness runs no cell from the extra policy call of a chat turn") {
    val extra = folded(
      journal((turnEntries(config(steps = 0)) ++ Vector(Entry.StepStarted(0), Entry.Acted("", "", Some("1"))))*)
    )
    assertEquals(nextPlan(extra), Plan.End(TurnOutcome.Exhausted))
  }

  test("Next rules: during the policy call, next waits") {
    assertEquals(nextPlan(after(Entry.StepStarted(0))), Plan.Wait)
  }

  test("Next rules: after Acted with code, next runs the cell") {
    assertEquals(nextPlan(inCell), Plan.RunCell(cell, "1 + 1"))
  }

  test("Next rules: a reply with no cell ends the turn with Replied") {
    assertEquals(
      nextPlan(after(Entry.StepStarted(0), Entry.Acted("", "an answer", None))),
      Plan.End(TurnOutcome.Replied("an answer"))
    )
  }

  test("Next rules: a cell that calls submit ends the turn with Submitted") {
    val value = Json.Number(42)
    val done  = after(
      Entry.StepStarted(0),
      Entry.Acted("", "", Some("submit(42)")),
      Entry.Observed("", CellOutcome.Submitted(value), Map.empty)
    )
    assertEquals(nextPlan(done), Plan.End(TurnOutcome.Submitted(value)))
  }

  test("Next rules: after a cell, next calls the policy for the next step") {
    val done = after(
      Entry.StepStarted(0),
      Entry.Acted("", "", Some("1 + 1")),
      Entry.Observed("2", CellOutcome.Ok, Map.empty)
    )
    assertEquals(nextPlan(done), Plan.CallPolicy(1, mustAnswer = false))
  }

  /** The turn of `s` after a `StopRequested`. A turn that stops already gets no second one, as from `decide`. */
  private def stoppedOf(s: SessionState): SessionState =
    if s.stopping then s else commit(s, Vector(Entry.StopRequested("stop")))

  property("Stop: after StopRequested, next ends the turn with Aborted") {
    forAll(states) { s =>
      if s.position != Position.NoTurn then assertEquals(nextPlan(stoppedOf(s)), Plan.End(TurnOutcome.Aborted))
    }
  }

  property("Stop: after StopRequested, decide accepts no new intent") {
    forAll(states) { s =>
      if s.position != Position.NoTurn then
        val stopped = stoppedOf(s)
        val cellNow = stopped.position match
          case Position.InCell(_, c, _) => c
          case _                        => 0L
        val step = stopped.position match
          case Position.BeforeStep(i) => i
          case _                      => 0
        val intents = Vector(
          Entry.StepStarted(step),
          Entry.Acted("", "", Some("1")),
          Entry.EffectStarted(EffectId(cellNow, 1000), "write", Json.Null)
        )
        for intent <- intents do
          assertEquals(Move.checked(stopped, intent).left.map(_.entry), Left(intent))
          // A move of the intent from before the stop is refused too.
          Move.checked(s, intent).foreach { move =>
            assertEquals(decide(Command.Commit(Vector(move)), stopped), Left(Rejection.OutOfOrder(intent)))
          }
    }
  }
