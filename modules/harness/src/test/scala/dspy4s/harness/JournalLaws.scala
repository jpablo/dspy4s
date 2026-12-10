package dspy4s.harness

import dspy4s.harness.kernel.{state as foldOf, *}
import dspy4s.harness.kernel.TestStates.*
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAllNoShrink
import zio.blocks.schema.json.Json

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}

import Support.*

/** The laws of the journal in memory (CODE_HARNESS_DESIGN.md, 4.7 and 9): it is the writer of one call. */
class JournalLaws extends ScalaCheckSuite:

  private val sources: Gen[Source] = Gen.oneOf(Source.User, Source.Harness, Source.Policy)

  /** The `Commit` of `entry` at `s`: its checked move, or no move when the entry does not fit at `s`. */
  private def commitAt(entry: Entry)(s: SessionState): Command =
    Command.Commit(checkedMove(s, entry).toOption.toVector)

  /** Commands in any order, so some of them are refused. A `Commit` holds a move, so it comes from the state. */
  private val commands: Gen[SessionState => Command] = Gen.oneOf(
    Gen.const((_: SessionState) => Command.Activate(versions, config())),
    Gen.oneOf("r1", "r2", "r3").map(id => (_: SessionState) => Command.Send(RequestId(id), s"message $id", Map.empty)),
    Gen.choose(0, 2).map(i => commitAt(Entry.StepStarted(i))),
    Gen.const(commitAt(Entry.Acted("", "an answer", None))),
    Gen.const(commitAt(Entry.TurnEnded(TurnOutcome.Exhausted))),
    Gen.const((_: SessionState) => Command.Abort("stop")),
    Gen.const((_: SessionState) => Command.Close(SessionOutcome.Parked, "done"))
  )

  // No shrink: a list of commands can have a large search for a smaller failure.
  property("Journal: the state is the fold of the log") {
    forAllNoShrink(Gen.listOf(Gen.zip(commands, sources))) { steps =>
      val j = journal()
      steps.foreach((command, sender) => j.run(command(j.state), sender): Unit)
      assertEquals(foldOf(j.log), Right(j.state))
    }
  }

  property("Journal: run commits the entries of decide with the next seq, and a refused command adds nothing") {
    forAllNoShrink(Gen.listOf(Gen.zip(commands, sources)), commands, sources) { (before, commandAt, sender) =>
      val j = journal()
      before.foreach((c, s) => j.run(c(j.state), s): Unit)
      val (state, log) = (j.state, j.log)
      val command      = commandAt(state)
      val result       = j.run(command, sender)
      decide(command, state, sender) match
        case Left(rejection) =>
          assertEquals(result, Left(rejection))
          assertEquals(j.log, log)
        case Right(entries) =>
          assertEquals(result, Right(j.state))
          val added = j.log.drop(log.size)
          assertEquals(added.map(_.entry), entries)
          assertEquals(added.map(_.seq), entries.indices.toVector.map(state.nextSeq + _))
    }
  }

  // A child of a work session writes its journal to its file as it commits (CODE_HARNESS_DESIGN.md, 8.2), so the sink
  // must get each row once, in the order of the log.
  property(
    "Journal: the sink gets the rows of each commit that the journal takes, so the rows of the sink are the log"
  ) {
    forAllNoShrink(Gen.listOf(Gen.zip(commands, sources))) { steps =>
      val sunk = java.util.concurrent.ConcurrentLinkedQueue[Vector[Logged]]()
      val j    = MemoryJournal(() => 1000L, Secrets.none, rows => sunk.add(rows): Unit)
      steps.foreach((command, sender) => j.run(command(j.state), sender): Unit)
      val commits = sunk.toArray(Array.empty[Vector[Logged]]).toVector
      assertEquals(commits.flatten, j.log)
      assert(commits.forall(_.nonEmpty), commits.toString)
    }
  }

  test("Journal: each entry has the time of the clock and the source of its command") {
    val j = MemoryJournal(() => 4242L, Secrets.none)
    j.run(Command.Activate(versions, config()), Source.Harness): Unit
    j.run(Command.Send(RequestId("r"), "hello", Map.empty), Source.User): Unit
    j.commitEntries(Entry.StepStarted(0)): Unit
    j.run(commitOf(j.state, Entry.Acted("", "hi", None)), Source.Policy): Unit
    assert(j.log.forall(_.meta.atMillis == 4242L))
    val sources = j.log.map(logged => (logged.entry, logged.meta.source))
    assert(sources.contains((Entry.Input(RequestId("r"), "hello", Map.empty, Source.User), Source.User)))
    assert(sources.contains((Entry.StepStarted(0), Source.Harness)))
    assert(sources.contains((Entry.Acted("", "hi", None), Source.Policy)))
  }

  test("Journal: the mask hides each known secret before the commit") {
    val secret = "fake-secret-value-1"
    val j      = journal(Secrets(Map("FAKE_KEY" -> secret)))
    j.run(Command.Activate(versions, config()), Source.Harness): Unit
    j.run(Command.Send(RequestId("r"), s"use $secret now", Map("k" -> Json.String(secret))), Source.User): Unit
    val inputs = j.log.collect { case Logged(_, _, input: Entry.Input) => input }
    assertEquals(
      inputs,
      Vector(Entry.Input(
        RequestId("r"),
        "use «secret:FAKE_KEY» now",
        Map("k" -> Json.String("«secret:FAKE_KEY»")),
        Source.User
      ))
    )
    assert(!j.log.toString.contains(secret))
  }

  test("Journal: commands from several threads each commit once, with distinct seq") {
    val j = journal()
    j.run(Command.Activate(versions, config()), Source.Harness): Unit
    val pool  = Executors.newFixedThreadPool(8)
    val start = CountDownLatch(1)
    try
      (0 until 200).foreach { i =>
        val send: Runnable = () =>
          start.await()
          j.run(Command.Send(RequestId(s"r$i"), s"m$i", Map.empty), Source.User): Unit
        pool.submit(send): Unit
      }
      start.countDown()
    finally
      pool.shutdown()
      pool.awaitTermination(30, TimeUnit.SECONDS): Unit
    val inputs = j.log.collect { case Logged(_, _, Entry.Input(id, _, _, _)) => id }
    assertEquals(inputs.distinct.size, 200)
    assertEquals(j.log.map(_.seq), j.log.indices.toVector.map(_.toLong))
    assertEquals(foldOf(j.log), Right(j.state))
  }
