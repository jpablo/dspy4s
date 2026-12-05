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

  test("Next rules: after a reply that did not parse, next calls the policy for the next step") {
    val failed = after(Entry.StepStarted(0), Entry.Unparsed("Missing required output field: code", "Here"))
    assertEquals(nextPlan(failed), Plan.CallPolicy(1, mustAnswer = false))
  }

  test("Next rules: the last step is the step steps of a chat and the step steps - 1 of a program call") {
    import Moves.lastStep
    def lastOf(kind: TurnKind, steps: Int): Vector[Boolean] =
      val c = config(kind = kind, steps = steps)
      // Each step before the step `i` had a reply that did not parse, so `next` called the policy again.
      (0 to steps).toVector.filter(i => i < steps || kind == TurnKind.Chat).map { i =>
        val before = (0 until i).flatMap(n => Vector(Entry.StepStarted(n), Entry.Unparsed("e", "")))
        val s      = folded(journal((turnEntries(c) ++ before :+ Entry.StepStarted(i))*))
        s.asPolicy.flatMap(Running.of).fold(fail(s"no call to the policy at the step $i"))(_.lastStep)
      }
    assertEquals(lastOf(TurnKind.Chat, 2), Vector(false, false, true))
    assertEquals(lastOf(TurnKind.Program, 2), Vector(false, true))
  }

  property("Next rules: lastStep is true when next gives no call to the policy after an Unparsed of the step") {
    import Moves.{lastStep, unparsed}
    forAll(schedules) { run =>
      for s <- everyState(run); r <- s.asPolicy.flatMap(Running.of) do
        val later = next(r.unparsed("e", "s").after) match
          case Next.CallPolicy(_, _) => true
          case _                     => false
        assertEquals(r.lastStep, !later, s"${r.turn.life.phase} in a ${s.config.kind} of ${s.config.steps} steps")
    }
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
          Entry.Unparsed("e", "s"),
          Entry.EffectStarted(EffectId(cellNow, 1000), "write", Json.Null)
        )
        for intent <- intents do
          assertEquals(checkedMove(stopped, intent).left.map(_.entry), Left(intent))
          // A move of the intent from before the stop is refused too.
          checkedMove(s, intent).foreach { move =>
            assertEquals(decide(Command.Commit(Vector(move)), stopped), Left(Rejection.OutOfOrder(intent)))
          }
    }
  }
