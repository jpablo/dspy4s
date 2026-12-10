package dspy4s.harness.host

import dspy4s.harness.{ChainPlace, SummaryStore, Summarized}
import dspy4s.harness.kernel.SessionId

import java.nio.file.Path
import java.sql.{Connection, DriverManager}
import scala.util.{Try, Using}

/** The results of the `summarize` calls of the prefix summary of one session (CODE_HARNESS_CONTEXT.md, 8.4, step 3, and
  * the choice of 2026-12-08): the table `summary` of the session file, with the columns `session`, `digest`, `refused`
  * and `summary`, and a primary key on the first two. So a reopen reads the summaries, and it makes no call again.
  *
  * The chain of the moves that have a result (the review of 2026-12-09, finding 3): the table `chain`, with the columns
  * `session`, `covered`, `before`, `version` and `first`, and a primary key on the first three. A row links the place
  * of a move (`ChainPlace`) to the move. So a reopen or a change of the limit of the tail finds the stored chain, also
  * with another estimate of the tokens. One read of the table gives the move after a place.
  *
  * The format of a row of `chain` has the version `ChainVersion`. A row of another version gives no link. A file of an
  * older build has the table `summary` and no table `chain`, and the open makes the table `chain`. Then the walk of the
  * first update starts with no link, from the moves of the limit of now: it finds the stored results of that limit, and
  * the builder links them. A stored result of another limit stays out of use. The format of `summary` did not change: a
  * row is the result of the digest of its inputs, so it stays valid.
  *
  * The builder writes from its own thread, and the writer of the journal writes from its own thread. So the store has a
  * connection of its own, as `FileLines` has, and each connection waits up to `FileLines.BusyMillis` for the other. A
  * result never changes for a key, so `put` keeps the result of a key that has one. A move never changes for a place,
  * so `link` keeps the move of a place that has one.
  *
  * The summaries and the links are derived data: a failed read gives no result or no link, and a failed write keeps
  * none. Then the strategy calls again, or the walk takes the moves of the limit of now. Neither one ends a turn.
  */
final class FileSummaries private (connection: Connection, val session: SessionId) extends SummaryStore, AutoCloseable:

  def get(key: String): Option[Summarized] =
    synchronized {
      Try {
        Using.resource(connection.prepareStatement(FileSummaries.Select)) { select =>
          select.setString(1, session.value)
          select.setString(2, key)
          Using.resource(select.executeQuery()) { rows =>
            Option.when(rows.next())(
              if rows.getInt(1) != 0 then Summarized.Refused else Summarized.Made(rows.getString(2))
            )
          }
        }
      }.toOption.flatten
    }

  def put(key: String, result: Summarized): Unit =
    synchronized {
      Try {
        Using.resource(connection.prepareStatement(FileSummaries.Insert)) { insert =>
          insert.setString(1, session.value)
          insert.setString(2, key)
          result match
            case Summarized.Made(summary) =>
              insert.setInt(3, 0)
              insert.setString(4, summary)
            case Summarized.Refused =>
              insert.setInt(3, 1)
              insert.setString(4, "")
          insert.executeUpdate(): Unit
        }
      }: Unit
    }

  def moveAfter(place: ChainPlace): Option[Int] =
    synchronized {
      Try {
        Using.resource(connection.prepareStatement(FileSummaries.SelectLink)) { select =>
          select.setString(1, session.value)
          select.setInt(2, place.covered)
          select.setString(3, place.before)
          Using.resource(select.executeQuery()) { rows =>
            Option.when(rows.next() && rows.getInt(1) == FileSummaries.ChainVersion)(rows.getInt(2))
          }
        }
      }.toOption.flatten
    }

  def link(place: ChainPlace, first: Int): Unit =
    synchronized {
      Try {
        Using.resource(connection.prepareStatement(FileSummaries.InsertLink)) { insert =>
          insert.setString(1, session.value)
          insert.setInt(2, place.covered)
          insert.setString(3, place.before)
          insert.setInt(4, FileSummaries.ChainVersion)
          insert.setInt(5, first)
          insert.executeUpdate(): Unit
        }
      }: Unit
    }

  def close(): Unit = synchronized(Try(connection.close()): Unit)

object FileSummaries:

  /** The version of the format of a row of the table `chain`. A row of another version gives no link. */
  val ChainVersion = 1

  private val Table =
    "create table if not exists summary (session text not null, digest text not null, refused integer not null, " +
      "summary text not null, primary key (session, digest))"

  private val ChainTable =
    "create table if not exists chain (session text not null, covered integer not null, before text not null, " +
      "version integer not null, first integer not null, primary key (session, covered, before))"

  private val SelectLink = "select version, first from chain where session = ? and covered = ? and before = ?"

  // A place that has a move keeps it.
  private val InsertLink =
    "insert or ignore into chain (session, covered, before, version, first) values (?, ?, ?, ?, ?)"

  private val Select = "select refused, summary from summary where session = ? and digest = ?"

  // A key that has a result keeps it.
  private val Insert = "insert or ignore into summary (session, digest, refused, summary) values (?, ?, ?, ?)"

  /** The store of the session file at `path`. It makes the tables `summary` and `chain` when the file has none. */
  def open(path: Path, session: SessionId): Either[String, FileSummaries] =
    Try {
      val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
      try
        Using.resource(connection.createStatement()) { statement =>
          statement.execute(s"pragma busy_timeout = ${FileLines.BusyMillis}"): Unit
          statement.execute(Table): Unit
          statement.execute(ChainTable): Unit
        }
        FileSummaries(connection, session)
      catch
        case e: Exception =>
          connection.close()
          throw e
    }.toEither.left.map(e => s"the summary table of $path did not open: ${e.getMessage}")
