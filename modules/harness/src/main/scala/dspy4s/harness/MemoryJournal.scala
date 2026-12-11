package dspy4s.harness

import dspy4s.harness.kernel.{Command, Logged, Meta, Rejection, SessionState, Source, decide, evolve, sourceOf, taintOf}

/** A journal in memory (CODE_HARNESS_DESIGN.md, 9): `Harness.forward` needs no writer and no thread other than the cell
  * thread. It is the writer of 5.6 for one call: each entry gets the next `seq`, the time of `clock`, its source from
  * `sourceOf`, and the mask of `secrets` before it joins the log. A command that `decide` refuses adds nothing.
  *
  * The state is the fold of the masked entries, so the state and the log always agree (4.7, Fold). A command whose
  * masked entries do not fold adds nothing, and gets `Rejection.OutOfOrder` with the first entry that does not fold. A
  * cell thread and a stop can call `run` at the same time, so `run` holds a lock.
  *
  * `committed` gets the masked rows of each command that the journal takes, after the rows join the log and inside the
  * lock. So it gets each row of the log once, in the order of `seq`, and a command that adds no row does not call it. A
  * child of `rlm` gives its rows to the sink of its tree there (`ChildJournal.committed`), so a work session writes
  * them to the file of the child as they commit (CODE_HARNESS_DESIGN.md, 8.2). It must not throw, and it must not call
  * this journal.
  */
final class MemoryJournal(clock: () => Long, secrets: Secrets, committed: Vector[Logged] => Unit = _ => ())
    extends Journal:
  private var entries = Vector.empty[Logged]
  private var current = SessionState.initial

  def state: SessionState = synchronized(current)

  def log: Vector[Logged] = synchronized(entries)

  def run(command: Command, sender: Source): Either[Rejection, SessionState] =
    synchronized {
      decide(command, current, sender).flatMap { added =>
        val rows = added.zipWithIndex.map { (entry, i) =>
          val meta = Meta(clock(), sourceOf(command, sender, entry), taintOf(current, added, entry), required = true)
          Logged(current.nextSeq + i, meta, secrets.mask(entry))
        }
        rows
          .foldLeft[Either[Rejection, SessionState]](Right(current)) { (folded, logged) =>
            folded.flatMap(evolve(_, logged).left.map(_ => Rejection.OutOfOrder(logged.entry)))
          }
          .map { now =>
            entries = entries ++ rows
            current = now
            if rows.nonEmpty then committed(rows)
            now
          }
      }
    }
