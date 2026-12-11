package dspy4s.harness.host

import dspy4s.harness.{EstimateStore, PieceKey, PieceTokens, TokenEstimate, TokenRatio}
import dspy4s.harness.kernel.SessionId

import java.nio.file.Path
import java.sql.{Connection, DriverManager, Types}
import scala.util.{Try, Using}

/** The estimates of the tokens of one session, one for each model (CODE_HARNESS_CONTEXT.md, 8.1, rules 1 and 8, 8.5,
  * and the review of 2026-12-09, findings 1 and 4). The session file has two tables:
  *
  *   - `estimate`, with the columns `session`, `model`, `version`, `kind`, `ratio`, `window_tokens`, `part`,
  *     `system_chars` and `system_digest`, and a primary key on the first two. So a reopen starts from the ratio, the
  *     window, the part and the system piece of the activation before. Then the tail of its first turn finds the
  *     summaries of the session.
  *   - `piece_tokens`, with the columns `session`, `model`, `version`, `chars`, `digest` and `tokens`, and a primary
  *     key on the columns of the key of a piece (`PieceKey`). A count never changes (invariant I2), so a write of a key
  *     that the table has keeps the row before. A session has a few thousand rows at most: a text below
  *     `PieceKey.MinChars` is not a piece.
  *
  * The format of a row has the version `Version`. A file with no table gets one at the open, so each model starts at
  * `TokenEstimate.start` with no counts. A table `estimate` of a build before version 4 has no column `system_digest`,
  * and the open makes it again with no rows. Its rows are of version 1, 2 or 3, and this build does not read them. A
  * row of another version gives no value, and a row that `TokenEstimate.stored` refuses gives no value too. Then the
  * model starts at `TokenEstimate.start`, and the next write of this build puts its own row. A row of `piece_tokens` of
  * another version, or a row that `PieceKey.stored` refuses, gives no count, and the other rows stay in use.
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
        val pieces = piecesOf(model)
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
              val chars  = rows.getInt(6)
              val sized  = !rows.wasNull()
              val digest = Option(rows.getString(7))
              val system = FileEstimates.systemOf(model, Option.when(sized)(chars), digest)
              for
                parsed <- FileEstimates.ratioOf(kind, ratio)
                piece  <- system
                value  <- TokenEstimate.stored(parsed, known, part, piece, pieces).toOption
              yield value
            }.flatten
          }
        }
      }.toOption.flatten
    }

  /** The counts of the pieces of `model` in the table `piece_tokens`. A row of another version and a row that is not a
    * count give no count.
    */
  private def piecesOf(model: String): PieceTokens =
    val rows = Using.resource(connection.prepareStatement(FileEstimates.SelectPieces)) { select =>
      select.setString(1, session.value)
      select.setString(2, model)
      select.setInt(3, FileEstimates.Version)
      Using.resource(select.executeQuery()) { found =>
        Iterator.continually(found).takeWhile(_.next()).flatMap { row =>
          PieceKey.stored(model, row.getInt(1), row.getString(2)).toOption.map(_ -> row.getLong(3))
        }.toVector
      }
    }
    PieceTokens.stored(rows.filter(_._2 >= 1)).getOrElse(PieceTokens.empty)

  def putPieces(model: String, counts: Map[PieceKey, Long]): Unit =
    synchronized {
      Try {
        Using.resource(connection.prepareStatement(FileEstimates.InsertPiece)) { insert =>
          counts.foreach { (key, tokens) =>
            insert.setString(1, session.value)
            insert.setString(2, model)
            insert.setInt(3, FileEstimates.Version)
            insert.setInt(4, key.chars)
            insert.setString(5, key.digest)
            insert.setLong(6, tokens)
            insert.addBatch()
          }
          insert.executeBatch(): Unit
        }
      }: Unit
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
          value.system match
            case Some(key) =>
              insert.setInt(8, key.chars)
              insert.setString(9, key.digest)
            case None =>
              insert.setNull(8, Types.INTEGER)
              insert.setNull(9, Types.VARCHAR)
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
    *   - Version 4 (CODE_HARNESS_CONTEXT.md, 8.5): the columns `system_chars` and `system_digest` hold the key of the
    *     system piece of the last counted request (both null for none), and the table `piece_tokens` holds the counts
    *     of the pieces. A row of version 3 has no system piece, so a reopen does not read it.
    */
  val Version = 4

  /** The kind of the ratio of a row: the start value (`TokenRatio.Start`). */
  private[host] val StartKind = "start"

  /** The kind of the ratio of a row: a measure (`TokenRatio.Measured`). */
  private[host] val MeasuredKind = "measure"

  /** The system piece of a row with the columns `chars` and `digest`: none in each column gives no piece, and a key
    * that `PieceKey.stored` refuses, or only one of the two columns, gives a row that does not agree with itself (the
    * outer none).
    */
  private def systemOf(model: String, chars: Option[Int], digest: Option[String]): Option[Option[PieceKey]] =
    (chars, digest) match
      case (None, None)          => Some(None)
      case (Some(c), Some(text)) => PieceKey.stored(model, c, text).toOption.map(Some(_))
      case _                     => None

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
      "kind text not null, ratio real, window_tokens integer, part real not null, system_chars integer, " +
      "system_digest text, primary key (session, model))"

  private val PieceTable =
    "create table if not exists piece_tokens (session text not null, model text not null, version integer not null, " +
      "chars integer not null, digest text not null, tokens integer not null, " +
      "primary key (session, model, version, chars, digest))"

  /** The columns of the table `estimate` of the file. */
  private val Columns = "select name from pragma_table_info('estimate')"

  private val Select = "select version, kind, ratio, window_tokens, part, system_chars, system_digest from estimate " +
    "where session = ? and model = ?"

  // The value of a model changes: a new row takes the place of the row before.
  private val Insert = "insert or replace into estimate (session, model, version, kind, ratio, window_tokens, part, " +
    "system_chars, system_digest) values (?, ?, ?, ?, ?, ?, ?, ?, ?)"

  private val SelectPieces =
    "select chars, digest, tokens from piece_tokens where session = ? and model = ? and version = ?"

  // A count never changes (invariant I2): a key that the table has keeps its row.
  private val InsertPiece =
    "insert or ignore into piece_tokens (session, model, version, chars, digest, tokens) values (?, ?, ?, ?, ?, ?)"

  /** The store of the session file at `path`. It makes the tables `estimate` and `piece_tokens` when the file has none.
    * A table `estimate` of a build before version 4 has no column `system_digest`, and the open makes it again. Its
    * rows give no value in this build.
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
          if columns.nonEmpty && !columns.contains("system_digest") then statement.execute("drop table estimate"): Unit
          statement.execute(Table): Unit
          statement.execute(PieceTable): Unit
        }
        FileEstimates(connection, session)
      catch
        case e: Exception =>
          connection.close()
          throw e
    }.toEither.left.map(e => s"the estimate table of $path did not open: ${e.getMessage}")
