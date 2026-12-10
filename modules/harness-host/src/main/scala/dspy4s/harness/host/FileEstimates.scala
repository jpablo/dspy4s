package dspy4s.harness.host

import dspy4s.harness.{EstimateStore, TokenEstimate, TokenRatio}
import dspy4s.harness.kernel.SessionId

import java.nio.file.Path
import java.sql.{Connection, DriverManager, Types}
import scala.util.{Try, Using}

/** The estimates of the tokens of one session, one for each model (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and 8, and the
  * review of 2026-12-09, findings 1 and 4): the table `estimate` of the session file, with the columns `session`,
  * `model`, `version`, `kind`, `ratio`, `window_tokens` and `part`, and a primary key on the first two. So a reopen
  * starts from the ratio, the window and the part of the activation before. Then the tail of its first turn finds the
  * summaries of the session.
  *
  * The format of a row has the version `Version`. A file with no table gets one at the open, so each model starts at
  * `TokenEstimate.start`. A table of a build before version 3 has no column `kind`, and the open makes it again with no
  * rows. Its rows are of version 1 or 2, and this build does not read them. A row of another version gives no value,
  * and a row that `TokenEstimate.stored` refuses gives no value too. Then the model starts at `TokenEstimate.start`,
  * and the next write of this build puts its own row.
  *
  * The writer of the journal pins on its thread, and the worker writes an overflow on its thread. So the store has a
  * connection of its own, as `FileLines` has, and each connection waits up to `FileLines.BusyMillis` for the other.
  *
  * The estimates are derived data: a failed read gives no value, and a failed write keeps no value. Then a reopen can
  * start at `TokenEstimate.start` and make summaries again. Neither one ends a turn.
  */
final class FileEstimates private (connection: Connection, val session: SessionId) extends EstimateStore,
      AutoCloseable:

  def get(model: String): Option[TokenEstimate] =
    synchronized {
      Try {
        Using.resource(connection.prepareStatement(FileEstimates.Select)) { select =>
          select.setString(1, session.value)
          select.setString(2, model)
          Using.resource(select.executeQuery()) { rows =>
            Option.when(rows.next() && rows.getInt(1) == FileEstimates.Version) {
              val kind   = rows.getString(2)
              val value  = rows.getDouble(3)
              val ratio  = Option.when(!rows.wasNull())(value)
              val window = rows.getLong(4)
              val known  = Option.when(!rows.wasNull())(window)
              val part   = rows.getDouble(5)
              FileEstimates.ratioOf(kind, ratio).flatMap(TokenEstimate.stored(_, known, part).toOption)
            }.flatten
          }
        }
      }.toOption.flatten
    }

  def put(model: String, value: TokenEstimate): Unit =
    synchronized {
      Try {
        Using.resource(connection.prepareStatement(FileEstimates.Insert)) { insert =>
          insert.setString(1, session.value)
          insert.setString(2, model)
          insert.setInt(3, FileEstimates.Version)
          value.ratio match
            case TokenRatio.Start =>
              insert.setString(4, FileEstimates.StartKind)
              insert.setNull(5, Types.REAL)
            case TokenRatio.Measured(chars) =>
              insert.setString(4, FileEstimates.MeasuredKind)
              insert.setDouble(5, chars)
          value.window.fold(insert.setNull(6, Types.INTEGER))(insert.setLong(6, _))
          insert.setDouble(7, value.part)
          insert.executeUpdate(): Unit
        }
      }: Unit
    }

  def close(): Unit = synchronized(Try(connection.close()): Unit)

object FileEstimates:

  /** The version of the format of a row. A row of another version gives no value.
    *
    *   - Version 1: the ratio is the characters of the instructions and of the input texts of the policy signature for
    *     each prompt token. This is only a part of the request, so the ratio was too small (2.26 in place of about 3.9
    *     in the live check of 2026-12-09).
    *   - Version 2: the ratio is the characters of the text of each message of the request for each prompt token
    *     (`RequestSize`, CODE_HARNESS_CONTEXT.md, 8.1, rule 1). A row of version 1 has another meaning, so a reopen
    *     does not read it, and the model starts at `TokenEstimate.start`.
    *   - Version 3 (the decision of 2026-12-10): the column `kind` tells if the ratio is the start value (`start`, and
    *     the column `ratio` is null) or a measure (`measure`). A row can hold the start value next to a learned window
    *     or part. An example is an overflow error with no counts before the first record. The first record takes the
    *     place of the start value also after a reopen (`TokenEstimate.pinned`). A row of version 2 does not tell the
    *     kind, so a reopen does not read it.
    */
  val Version = 3

  /** The kind of the ratio of a row: the start value (`TokenRatio.Start`). */
  private[host] val StartKind = "start"

  /** The kind of the ratio of a row: a measure (`TokenRatio.Measured`). */
  private[host] val MeasuredKind = "measure"

  /** The ratio of a row of the kind `kind` and the column `ratio`, or none for a row that does not agree with itself:
    * the start value has no number, and a measure has one.
    */
  private def ratioOf(kind: String, ratio: Option[Double]): Option[TokenRatio] =
    (kind, ratio) match
      case (StartKind, None)           => Some(TokenRatio.Start)
      case (MeasuredKind, Some(value)) => Some(TokenRatio.Measured(value))
      case _                           => None

  private val Table =
    "create table if not exists estimate (session text not null, model text not null, version integer not null, " +
      "kind text not null, ratio real, window_tokens integer, part real not null, primary key (session, model))"

  /** The columns of the table `estimate` of the file. */
  private val Columns = "select name from pragma_table_info('estimate')"

  private val Select = "select version, kind, ratio, window_tokens, part from estimate where session = ? and model = ?"

  // The value of a model changes: a new row takes the place of the row before.
  private val Insert = "insert or replace into estimate (session, model, version, kind, ratio, window_tokens, part) " +
    "values (?, ?, ?, ?, ?, ?, ?)"

  /** The store of the session file at `path`. It makes the table `estimate` when the file has none. A table of a build
    * before version 3 has no column `kind`, and the open makes it again. Its rows give no value in this build.
    */
  def open(path: Path, session: SessionId): Either[String, FileEstimates] =
    Try {
      val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
      try
        Using.resource(connection.createStatement()) { statement =>
          statement.execute(s"pragma busy_timeout = ${FileLines.BusyMillis}"): Unit
          val columns = Using.resource(statement.executeQuery(Columns)) { rows =>
            Iterator.continually(rows).takeWhile(_.next()).map(_.getString(1)).toVector
          }
          if columns.nonEmpty && !columns.contains("kind") then statement.execute("drop table estimate"): Unit
          statement.execute(Table): Unit
        }
        FileEstimates(connection, session)
      catch
        case e: Exception =>
          connection.close()
          throw e
    }.toEither.left.map(e => s"the estimate table of $path did not open: ${e.getMessage}")
