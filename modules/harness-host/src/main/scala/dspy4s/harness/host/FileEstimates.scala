package dspy4s.harness.host

import dspy4s.harness.{EstimateStore, TokenEstimate}
import dspy4s.harness.kernel.SessionId

import java.nio.file.Path
import java.sql.{Connection, DriverManager, Types}
import scala.util.{Try, Using}

/** The estimates of the tokens of one session, one for each model (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and 8, and the
  * review of 2026-12-09, findings 1 and 4): the table `estimate` of the session file, with the columns `session`,
  * `model`, `version`, `ratio`, `window_tokens` and `part`, and a primary key on the first two. So a reopen starts from
  * the ratio, the window and the part of the activation before, and the tail of its first turn finds the summaries of
  * the session.
  *
  * The format of a row has the version `Version`. A file of an older build has no table, and the open makes it, so each
  * model starts at `TokenEstimate.start`. A row of another version, or a row that `TokenEstimate.stored` refuses, gives
  * no value, so the model starts at `TokenEstimate.start` too, and the next write of this build puts its own row.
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
              val ratio  = rows.getDouble(2)
              val window = rows.getLong(3)
              val known  = Option.when(!rows.wasNull())(window)
              TokenEstimate.stored(ratio, known, rows.getDouble(4)).toOption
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
          insert.setDouble(4, value.ratio)
          value.window.fold(insert.setNull(5, Types.INTEGER))(insert.setLong(5, _))
          insert.setDouble(6, value.part)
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
    */
  val Version = 2

  private val Table =
    "create table if not exists estimate (session text not null, model text not null, version integer not null, " +
      "ratio real not null, window_tokens integer, part real not null, primary key (session, model))"

  private val Select = "select version, ratio, window_tokens, part from estimate where session = ? and model = ?"

  // The value of a model changes: a new row takes the place of the row before.
  private val Insert =
    "insert or replace into estimate (session, model, version, ratio, window_tokens, part) values (?, ?, ?, ?, ?, ?)"

  /** The store of the session file at `path`. It makes the table `estimate` when the file has none. */
  def open(path: Path, session: SessionId): Either[String, FileEstimates] =
    Try {
      val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
      try
        Using.resource(connection.createStatement()) { statement =>
          statement.execute(s"pragma busy_timeout = ${FileLines.BusyMillis}"): Unit
          statement.execute(Table): Unit
        }
        FileEstimates(connection, session)
      catch
        case e: Exception =>
          connection.close()
          throw e
    }.toEither.left.map(e => s"the estimate table of $path did not open: ${e.getMessage}")
