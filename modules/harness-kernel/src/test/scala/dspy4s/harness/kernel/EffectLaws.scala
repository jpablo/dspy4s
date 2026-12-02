package dspy4s.harness.kernel

import TestStates.*

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll

import Fixtures.*
import Schedules.*

/** The laws Effect, Repair, Flush and Job of 4.7. */
class EffectLaws extends ScalaCheckSuite:

  private def effectIds(journal: Vector[Logged]): (Vector[EffectId], Vector[EffectId]) =
    val starts = journal.collect { case Logged(_, _, Entry.EffectStarted(id, _, _)) => id }
    val dones  = journal.collect { case Logged(_, _, Entry.EffectDone(id, _)) => id }
    (starts, dones)

  property("Effect: after a repair, each intent of a guest API call has exactly one outcome") {
    forAll(schedules) { run =>
      val (starts, dones) = effectIds(append(run.journal, repair(folded(run.journal)).map(_.entry)))
      for id <- starts do assertEquals(dones.count(_ == id), 1, s"the outcomes of $id")
    }
  }

  property("Effect: after a repair, each cell has exactly one Observed") {
    forAll(schedules) { run =>
      val repaired = append(run.journal, repair(folded(run.journal)).map(_.entry)).map(_.entry)
      val cells    = repaired.count { case Entry.Acted(_, _, Some(_)) => true; case _ => false }
      val observed = repaired.count { case Entry.Observed(_, _, _) => true; case _ => false }
      assertEquals(observed, cells)
    }
  }

  property("Effect: each outcome comes after its intent") {
    forAll(schedules) { run =>
      val entries = run.journal.map(_.entry)
      // The ids of the intents before each entry.
      val before = entries.scanLeft(Set.empty[EffectId]) {
        case (ids, Entry.EffectStarted(id, _, _)) => ids + id
        case (ids, _)                             => ids
      }
      for (entry, ids) <- entries.zip(before) do
        entry match
          case Entry.EffectDone(id, _) => assert(ids(id), s"the outcome of $id comes before its intent")
          case _                       => ()
    }
  }

  property("Repair: repair closes each open part") {
    forAll(states) { s =>
      val repaired = commit(s, repair(s).map(_.entry))
      assert(repaired.open.isEmpty, s"open effects after the repair: ${repaired.open}")
      assertEquals(repaired.position, Position.NoTurn)
    }
  }

  property("Repair: repair of the state after a repair is empty") {
    forAll(states)(s => assertEquals(repair(commit(s, repair(s).map(_.entry))), Vector.empty))
  }

  property("Flush: after a power loss, each guest API call that changed the world has its intent in the journal") {
    forAll(schedules) { run =>
      val kept = run.journal.take(run.durable).collect { case Logged(_, _, Entry.EffectStarted(id, _, _)) => id }.toSet
      for id <- run.changed do assert(kept(id), s"the intent of $id is gone")
    }
  }

  property("Flush: after a power loss, each Input for which a sender got an answer is in the journal") {
    forAll(schedules) { run =>
      val kept = run.journal.take(run.durable).collect { case Logged(_, _, Entry.Input(r, _, _, _)) => r }.toSet
      for request <- run.answered do assert(kept(request), s"the input of $request is gone")
    }
  }

  test("Flush: Input, Activated and an EffectStarted that is not read-only need a flush") {
    val id = EffectId(cell, 0)
    assert(needsFlush(Entry.Input(RequestId("r"), "hi", Map.empty, Source.User)))
    assert(needsFlush(activated()))
    assert(needsFlush(Entry.EffectStarted(id, "write", args)))
    assert(!needsFlush(Entry.EffectStarted(id, "read", args)))
    assert(!needsFlush(Entry.EffectDone(id, EffectResult.Unknown)))
    assert(!needsFlush(Entry.TurnStarted))
  }

  property("Job: an Abort changes no job") {
    forAll(schedules) { run =>
      for s <- everyState(run) do
        decide(Command.Abort("stop"), s) match
          case Right(entries) => assertEquals(commit(s, entries).jobs, s.jobs)
          case Left(_)        => ()
    }
  }

  test("Job: a stop covers only the jobs with an intent before it") {
    val spawned = folded(
      journal(
        (cellEntries() ++ Vector(
          Entry.JobsStopRequested(JobSelector.OfLastTurn, "stop"),
          Entry.EffectStarted(EffectId(cell, 0), "spawn", args)
        ))*
      )
    )
    assertEquals(spawned.jobs.get(EffectId(cell, 0)).map(_.stopRequested), Some(false))
  }

  test("Job: after Abort and then StopJobs(OfLastTurn), no job of that turn starts or runs") {
    val job     = EffectId(cell, 0)
    val running = folded(journal((cellEntries() :+ Entry.EffectStarted(job, "spawn", args))*))
    val stopped = run(run(running, Command.Abort("stop")), Command.StopJobs(JobSelector.OfLastTurn, "stop all"))
    assertEquals(stopped.jobs.get(job).map(_.stopRequested), Some(true))
    val later = Entry.EffectStarted(EffectId(cell, 1), "spawn", args)
    assertEquals(Move.checked(stopped, later).left.map(_.entry), Left(later))
  }

  test("Job: StopJobs(OfLastTurn) leaves the jobs of an earlier turn") {
    val earlier = EffectId(cell, 0)
    val later   = EffectId(12, 0)
    val s       = folded(
      journal(
        (cellEntries() ++ Vector(
          Entry.EffectStarted(earlier, "spawn", args),
          Entry.EffectDone(earlier, EffectResult.Value(args, "job")),
          Entry.Observed("", CellOutcome.Ok, Map.empty),
          Entry.TurnEnded(TurnOutcome.Replied("started")),
          Entry.Input(RequestId("r2"), "more", Map.empty, Source.User),
          Entry.TurnStarted,
          Entry.StepStarted(0),
          Entry.Acted("", "", Some("spawn()")),
          Entry.EffectStarted(later, "spawn", args),
          Entry.JobsStopRequested(JobSelector.OfLastTurn, "stop")
        ))*
      )
    )
    assertEquals(s.jobs.get(earlier).map(_.stopRequested), Some(false))
    assertEquals(s.jobs.get(later).map(_.stopRequested), Some(true))
  }

  property("Job: StopJobs(OfLastTurn) marks only the jobs of the last turn") {
    // `StopJobs` of a session that has ended gets `SessionClosed`.
    forAll(schedules) { run =>
      for s <- everyState(run) if !s.closed do
        val stopped = commit(s, Vector(Entry.JobsStopRequested(JobSelector.OfLastTurn, "stop")))
        for (id, job) <- stopped.jobs do
          val expected = s.jobs.get(id).exists(_.stopRequested) || job.turn == s.lastTurn
          assertEquals(job.stopRequested, expected, s"the job $id of the turn ${job.turn}, the last turn ${s.lastTurn}")
    }
  }

  property("Job: Ended stops all jobs") {
    // `Ended` comes only with no open turn (`Close`).
    forAll(states, Gen.oneOf(SessionOutcome.Merged, SessionOutcome.Parked)) { (s, outcome) =>
      s.life match
        case _: (Life.Idle | Life.Releasing) =>
          val closed = commit(s, Vector(Entry.Ended(outcome, "done")))
          assert(closed.jobs.values.forall(_.stopRequested), s"jobs after Ended: ${closed.jobs}")
        case _ => ()
    }
  }

  test("Job: after JobEnded the record of the job holds its end, and a later stop mark keeps the end") {
    // A later host gives the end as the status of the job, and not Lost (10.3).
    val job     = EffectId(cell, 0)
    val spawned = folded(journal((cellEntries() :+ Entry.EffectStarted(job, "spawn", args))*))
    assertEquals(spawned.jobs.get(job).map(_.end), Some(None))
    val ended = commit(spawned, Vector(Entry.JobEnded(job, JobEnd.Exited(3))))
    assertEquals(ended.jobs.get(job), Some(JobRecord(spawned.lastTurn, stopRequested = false, Some(JobEnd.Exited(3)))))
    // The spawn gets its outcome and the turn ends, because `Ended` comes only with no open turn.
    val idle = commit(
      ended,
      Vector(
        Entry.EffectDone(job, EffectResult.Value(args, "")),
        Entry.Observed("", CellOutcome.Ok, Map.empty),
        Entry.TurnEnded(TurnOutcome.Replied("done"))
      )
    )
    val marked = commit(idle, Vector(Entry.Ended(SessionOutcome.Parked, "done")))
    assertEquals(marked.jobs.get(job), Some(JobRecord(spawned.lastTurn, stopRequested = true, Some(JobEnd.Exited(3)))))
  }

  // In a live run of 2026-11-16, /stopjob of a job that had ended with the exit code 0 was accepted: the client said
  // that the job stops, and /jobs then showed it as stopped.
  test("Job: a stop of one job that has ended is refused with words that say so, and a stop of a running job is not") {
    val job     = EffectId(cell, 0)
    val spawned = folded(journal((cellEntries() :+ Entry.EffectStarted(job, "spawn", args))*))
    val ended   = commit(spawned, Vector(Entry.JobEnded(job, JobEnd.Exited(0))))
    decide(Command.StopJobs(JobSelector.One(job), "stop"), ended) match
      case Left(rejection) => assert(rejection.words.contains("has ended"), rejection.words)
      case Right(entries)  => fail(s"the stop of an ended job was accepted: $entries")
    assert(decide(Command.StopJobs(JobSelector.One(job), "stop"), spawned).isRight)
  }

  property("Job: a JobEnded changes only the end of its job, and nothing for a job that the state does not have") {
    val end = JobEnd.Exited(7)
    forAll(schedules) { run =>
      // `RecordJobEnd` of a session that has ended gets `SessionClosed`.
      for s <- everyState(run) if !s.closed; job <- s.jobs.keys.toVector.take(1) :+ EffectId(-1L, 0) do
        val after = commit(s, Vector(Entry.JobEnded(job, end)))
        assertEquals(after.jobs.keySet, s.jobs.keySet)
        for (id, record) <- s.jobs do
          assertEquals(after.jobs(id), if id == job then record.copy(end = Some(end)) else record, s"the job $id")
        assertEquals(after.edit(jobs = s.jobs), s.edit(nextSeq = s.nextSeq + 1))
    }
  }

  property("Job: a journal has at most one JobEnded for each job, and it comes after the spawn of the job") {
    forAll(schedules) { run =>
      val entries = run.journal.map(_.entry)
      val spawned = entries.scanLeft(Set.empty[EffectId]) {
        case (ids, Entry.EffectStarted(id, "spawn", _)) => ids + id
        case (ids, _)                                   => ids
      }
      for (entry, ids) <- entries.zip(spawned) do
        entry match
          case Entry.JobEnded(job, _) => assert(ids(job), s"the end of $job comes before its spawn")
          case _                      => ()
      val ends = entries.collect { case Entry.JobEnded(job, _) => job }
      assertEquals(ends.distinct, ends)
    }
  }

  test("Job: the random runs have ends of jobs, with an exit code and after a stop") {
    // So the laws of the random runs also see JobEnded.
    val ends = Iterator.continually(schedules.sample).flatten.take(300).flatMap(_.journal).collect {
      case Logged(_, _, Entry.JobEnded(_, end)) => end
    }.toSet
    assert(ends.exists { case JobEnd.Exited(_) => true; case _ => false }, ends.toString)
    assert(ends(JobEnd.Stopped), ends.toString)
  }

  property("Job: a journal fork starts with no jobs") {
    forAll(schedules)(run => assert(forkedOf(run.journal).jobs.isEmpty))
  }
