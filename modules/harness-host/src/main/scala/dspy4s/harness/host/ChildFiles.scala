package dspy4s.harness.host

import dspy4s.harness.{ChildJournal, ChildJournals}
import dspy4s.harness.kernel.{Logged, SessionId, needsFlush}

import java.nio.file.{Files as JFiles, Path}
import scala.util.Try

/** The journal files of the children of the session `session` of a work runtime (CODE_HARNESS_DESIGN.md, 8.2): the
  * journal of the child `child` goes to `WorkRuntime.childPath(root, session, child)`, in the format of the journal of
  * a session (`SessionFile`). A child writes the rows of each commit to its file while it runs (`ChildFile`), so a stop
  * of the JVM during a child keeps the rows that committed.
  *
  * Before 2026-12-08, the journal of a child reached its file only at the end of the child, so a stop of the JVM lost
  * it.
  */
final class ChildFiles(root: Path, session: SessionId) extends ChildJournals:
  def open(child: SessionId): ChildJournal = ChildFile(WorkRuntime.childPath(root, session, child), child)

/** The journal file of one child at `path` (`ChildFiles`). The file opens at the start of the child, and it closes at
  * its end (`ended`).
  *
  *   - `committed` appends the rows of one commit in one transaction. A commit with a row that `needsFlush` (4.1)
  *     reaches the disk before the commit returns, as for the writer of a session (`Writer`). So the file holds a
  *     prefix of the journal of the child, in the order of `seq`.
  *   - A failed open or a failed write does not change the value of the child. After a failed write, the next commits
  *     write nothing, so the file keeps a prefix with no gap.
  *   - `ended` writes the rows of `log` that are not in the file, with a flush, and closes the file. So after a failed
  *     write, the end of the child tries once more. After `ended`, a commit writes nothing.
  *
  * The journal of the child calls `committed` inside its lock, and `ended` runs on the thread of the child, so each
  * method holds the lock of this file. The file never calls the journal, so the two locks have one order.
  */
private final class ChildFile(path: Path, child: SessionId) extends ChildJournal:

  /** The open file, or none after a failed open or after `ended`. */
  private var file: Option[SessionFile] =
    Try(JFiles.createDirectories(path.getParent)): Unit
    SessionFile.open(path, child).toOption

  /** The `seq` of the last row in the file, or none before the first write. */
  private var last: Option[Long] = None

  /** True after a failed write. Then only `ended` writes. */
  private var failed = false

  def committed(rows: Vector[Logged]): Unit =
    synchronized {
      if !failed then write(rows, flush = rows.exists(row => needsFlush(row.entry)))
    }

  def ended(log: Vector[Logged]): Unit =
    synchronized {
      write(log.filter(row => last.forall(row.seq > _)), flush = true)
      file.foreach(_.close())
      file = None
    }

  /** Appends `rows` to the file. A failed write sets `failed`. */
  private def write(rows: Vector[Logged], flush: Boolean): Unit =
    file.foreach { open =>
      open.append(rows, flush) match
        case Right(()) => rows.lastOption.foreach(row => last = Some(row.seq))
        case Left(_)   => failed = true
    }
