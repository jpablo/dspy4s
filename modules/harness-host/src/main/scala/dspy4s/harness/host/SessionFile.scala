package dspy4s.harness.host

import dspy4s.harness.kernel.{Logged, SessionId}
import zio.blocks.schema.Schema
import zio.blocks.schema.json.JsonCodec

import java.nio.file.{Files as JFiles, Path}
import org.sqlite.SQLiteConfig

import java.sql.{Connection, DriverManager}
import scala.util.{Try, Using}

/** The journal file of one session (CODE_HARNESS_DESIGN.md, 10.2): `<root>/sessions/<id>.db`, a SQLite file with one
  * row for each entry.
  *
  *   - The table `journal` has the columns `session`, `seq`, `required` and `entry`, with a primary key on `session`
  *     and `seq`. The key rejects a stale writer of the file. Each row holds its session, so a copy of the rows moves a
  *     session to another file or to a server database (10.4).
  *   - `entry` holds the JSON of the `Logged` value, from its `Schema`. `required` is `Meta.required` in its own
  *     column, so a reader knows what to do with a row that it cannot decode (4.1): it skips the row when `required` is
  *     false, and it stops when `required` is true.
  *   - The file uses WAL, `synchronous=NORMAL` and `fullfsync=ON`. A commit that needs a flush (`needsFlush`, 4.1) runs
  *     its transaction with `synchronous=FULL`, and then sets `NORMAL` again. `synchronous` belongs to a connection, so
  *     the file holds one connection for its life, and no pool replaces it.
  *
  * Only the writer of the session uses the file, so the methods hold no lock. The lock against a second host is the
  * lock of `LocalHost`.
  */
final class SessionFile private (private val connection: Connection, val path: Path, val session: SessionId)
    extends AutoCloseable:

  /** Adds the rows of one commit in one transaction, or none of them. `flush` runs the transaction with
    * `synchronous=FULL`.
    */
  def append(rows: Vector[Logged], flush: Boolean): Either[String, Unit] =
    if rows.isEmpty then Right(())
    else
      Try {
        // `synchronous` cannot change inside a transaction, so it changes before the transaction and after it.
        if flush then pragma("synchronous = FULL")
        try
          lastSync = setting("synchronous")
          connection.setAutoCommit(false)
          try
            Using.resource(connection.prepareStatement(SessionFile.Insert)) { insert =>
              rows.foreach { row =>
                insert.setString(1, session.value)
                insert.setLong(2, row.seq)
                insert.setBoolean(3, row.meta.required)
                insert.setString(4, SessionFile.codec.encodeToString(row))
                insert.addBatch()
              }
              insert.executeBatch(): Unit
            }
            connection.commit()
          catch
            case e: Exception =>
              Try(connection.rollback()): Unit
              throw e
          finally connection.setAutoCommit(true)
        finally if flush then pragma("synchronous = NORMAL")
      }.toEither.left.map(e => s"the write to the journal $path failed: ${e.getMessage}")

  /** The rows with a `seq` from `from` on, in the order of `seq`. A row that does not decode is skipped when it is not
    * required, and gives an error when it is required.
    */
  def readFrom(from: Long): Either[String, Vector[Logged]] =
    Try {
      Using.resource(connection.prepareStatement(SessionFile.Select)) { select =>
        select.setString(1, session.value)
        select.setLong(2, from)
        Using.resource(select.executeQuery()) { rows =>
          val out   = Vector.newBuilder[Logged]
          var error = Option.empty[String]
          while error.isEmpty && rows.next() do
            SessionFile.codec.decode(rows.getString(3)) match
              case Right(logged)                       => out += logged: Unit
              case Left(problem) if rows.getBoolean(2) =>
                error = Some(s"the required row ${rows.getLong(1)} of the journal $path does not decode: $problem")
              case Left(_) => ()
          error.toLeft(out.result())
        }
      }
    }.toEither.left.map(e => s"the read of the journal $path failed: ${e.getMessage}").flatten

  /** The rows with a `seq` from `from` on, in the order of `seq`, as they are in the file: each with the text of its
    * `entry` column and its decoded value, or the error of its decode (docs/code-harness/OBSERVABILITY.md, 5.3). A row
    * that does not decode is a row too, so a reader can show it. The rows come from `eachRow`.
    */
  def rows(from: Long): Either[String, Vector[SessionFile.Row]] =
    val out = Vector.newBuilder[SessionFile.Row]
    eachRow(from)(row => out += row: Unit).map(_ => out.result())

  /** Gives each row of `rows(from)` to `use`, in the same order, when the read gets it from the file. So a reader that
    * sends each row on does not hold all the rows (5.5). An exception of the read or of `use` stops the read, and its
    * message comes in the error.
    */
  def eachRow(from: Long)(use: SessionFile.Row => Unit): Either[String, Unit] =
    eachSelected(SessionFile.Select, _.setLong(2, from))(use)

  /** Gives the rows of these entry kinds, after `after` and through `upTo`, in journal order. */
  def eachOfKinds(kinds: Vector[String], after: Long = -1, upTo: Long = Long.MaxValue)(
      use: SessionFile.Row => Unit
  ): Either[String, Unit] =
    if kinds.isEmpty then Right(())
    else
      val matches = Vector.fill(kinds.size)("instr(entry, ?) > 0").mkString(" or ")
      val sql     =
        s"select seq, required, entry from journal where session = ? and seq > ? and seq <= ? and ($matches) order by seq"
      eachSelected(
        sql,
        select =>
          select.setLong(2, after)
          select.setLong(3, upTo)
          kinds.zipWithIndex.foreach { (kind, index) =>
            select.setString(index + 4, SessionFile.entryKey(kind))
          }
      )(use)

  private def eachSelected(sql: String, bind: java.sql.PreparedStatement => Unit)(use: SessionFile.Row => Unit)
      : Either[String, Unit] =
    Try {
      Using.resource(connection.prepareStatement(sql)) { select =>
        select.setString(1, session.value)
        bind(select)
        Using.resource(select.executeQuery()) { rows =>
          while rows.next() do
            val text = rows.getString(3)
            use(SessionFile.Row(
              rows.getLong(1),
              rows.getBoolean(2),
              text,
              SessionFile.codec.decode(text).left.map(_.toString)
            ))
        }
      }
    }.toEither.left.map(e => s"the read of the journal $path failed: ${e.getMessage}")

  /** The last row with a `seq` up to `upTo` whose entry is the case `kind` of `Entry`, or none
    * (docs/code-harness/OBSERVABILITY.md, 5.8). The read goes back from `upTo`. It reads only the rows whose text has
    * `kind` as the key of its `entry` object, and it stops at the first row that decodes to that case. So a reader
    * finds the last `Activated` before an entry, and it does not decode each row between them.
    */
  def lastOfKind(kind: String, upTo: Long): Either[String, Option[SessionFile.Row]] =
    Try {
      Using.resource(connection.prepareStatement(SessionFile.LastOfKind)) { select =>
        select.setString(1, session.value)
        select.setLong(2, upTo)
        select.setString(3, SessionFile.entryKey(kind))
        Using.resource(select.executeQuery()) { rows =>
          Iterator.continually(rows.next()).takeWhile(identity).map { _ =>
            val text = rows.getString(3)
            SessionFile.Row(
              rows.getLong(1),
              rows.getBoolean(2),
              text,
              SessionFile.codec.decode(text).left.map(_.toString)
            )
          }.find(_.logged.exists(_.entry.productPrefix == kind))
        }
      }
    }.toEither.left.map(e => s"the read of the journal $path failed: ${e.getMessage}")

  /** The number of turns in this journal. SQLite reads just the entry kind, so a reader of an old catalog does not have
    * to load the contents of the journal.
    */
  def turnCount: Either[String, Long] =
    Try {
      Using.resource(connection.prepareStatement(SessionFile.CountTurns)) { select =>
        select.setString(1, session.value)
        Using.resource(select.executeQuery()) { rows =>
          rows.next(): Unit
          rows.getLong(1)
        }
      }
    }.toEither.left.map(e => s"the read of the journal $path failed: ${e.getMessage}")

  /** The largest `seq` of the session in the file, also of a row that does not decode, or -1 for no row. The writer
    * gives the next entry the `seq` after it.
    */
  def lastSeq: Long =
    Using.resource(connection.prepareStatement(SessionFile.Last)) { last =>
      last.setString(1, session.value)
      Using.resource(last.executeQuery()) { rows =>
        val seq = if rows.next() then rows.getLong(1) else -1L
        if rows.wasNull() then -1L else seq
      }
    }

  /** The value of `synchronous` in the transaction of the last commit: "2" for FULL and "1" for NORMAL. */
  private[host] def lastSynchronous: String = lastSync

  @volatile private var lastSync = ""

  /** The value of the setting `name` of the connection, for example `journal_mode` or `synchronous`. */
  def setting(name: String): String =
    require(name.matches("[a-z_]+"), s"not a setting: $name")
    Using.resource(connection.createStatement()) { statement =>
      Using.resource(statement.executeQuery(s"pragma $name")) { rows =>
        if rows.next() then rows.getString(1) else ""
      }
    }

  def close(): Unit = connection.close()

  private def pragma(text: String): Unit =
    Using.resource(connection.createStatement())(_.execute(s"pragma $text")): Unit

object SessionFile:

  // The codec writes this key with no spaces. A quote in a text value has a backslash before it.
  private def entryKey(kind: String): String = s""""entry":{"$kind":"""

  private val codec: JsonCodec[Logged] = summon[Schema[Logged]].jsonCodec

  private val Insert = "insert into journal (session, seq, required, entry) values (?, ?, ?, ?)"
  private val Select = "select seq, required, entry from journal where session = ? and seq >= ? order by seq"
  private val Last   = "select max(seq) from journal where session = ?"

  private val LastOfKind =
    "select seq, required, entry from journal where session = ? and seq <= ? and instr(entry, ?) > 0 order by seq desc"

  private val CountTurns = """select count(*) from journal where session = ? and case
      |when instr(entry, '"TurnStarted"') > 0 and json_valid(entry)
      |then json_type(entry, '$.entry.TurnStarted') = 'object' else 0 end""".stripMargin

  private val Table =
    "create table if not exists journal (session text not null, seq integer not null, required integer not null, " +
      "entry text not null, primary key (session, seq))"

  /** Opens the file at `path`. When the file does not exist, it makes the file with its table and its settings. A file
    * that is not a journal gives an error.
    */
  def open(path: Path, session: SessionId): Either[String, SessionFile] =
    Try {
      JFiles.createDirectories(path.toAbsolutePath.getParent): Unit
      val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
      try
        Using.resource(connection.createStatement()) { statement =>
          // A file that is not SQLite fails at its first statement.
          statement.execute("pragma journal_mode = WAL"): Unit
          statement.execute("pragma synchronous = NORMAL"): Unit
          statement.execute("pragma fullfsync = ON"): Unit
          // The store of the memory tree has its own connection to this file (7.1), so each one waits for the other.
          statement.execute(s"pragma busy_timeout = ${FileLines.BusyMillis}"): Unit
          statement.execute(Table): Unit
        }
        SessionFile(connection, path, session)
      catch
        case e: Exception =>
          connection.close()
          throw e
    }.toEither.left.map(e => s"the journal $path did not open: ${e.getMessage}")

  /** The folder of the journals under the root of a host: `<root>/sessions`. */
  def folderOf(root: Path): Path = root.resolve("sessions")

  /** Opens the journal at `path` to read it (`mode=ro`): a file that does not exist gives an error, and nothing on the
    * disk changes (8.7). The URL of the read is `readUrl`.
    */
  def readOnly(path: Path, session: SessionId): Either[String, SessionFile] =
    if !JFiles.isRegularFile(path) then Left(s"the journal $path does not exist")
    else
      Try {
        val settings = SQLiteConfig()
        settings.setReadOnly(true)
        settings.setBusyTimeout(FileLines.BusyMillis)
        SessionFile(DriverManager.getConnection(readUrl(path), settings.toProperties), path, session)
      }.toEither.left.map(e => s"the journal $path did not open: ${e.getMessage}")

  /** The URL of a read of the SQLite file at `path` with WAL. A read-only connection to a file with no `-wal` file
    * makes a `-wal` and a `-shm` file, and they stay after its close. A file with no `-wal` file has no open writer, so
    * its read uses `immutable=1`, and nothing comes on the disk. A file with a `-wal` file has an open writer (or a
    * writer that stopped), so its read uses that file, and it sees each commit of the writer.
    */
  private[host] def readUrl(path: Path): String =
    if JFiles.exists(path.resolveSibling(s"${path.getFileName}-wal")) then s"jdbc:sqlite:$path"
    else s"jdbc:sqlite:file:${path.toAbsolutePath.toUri.getRawPath}?immutable=1"

  /** The path of the file of `session` under the root of a host: `<root>/sessions/<id>.db`. */
  def pathOf(root: Path, session: SessionId): Path = folderOf(root).resolve(s"${session.value}.db")

  /** One row of a journal as it is in the file: its `seq`, its `required` flag, the text of its `entry` column, and its
    * decoded value or the error of its decode (`SessionFile.rows` and `SessionFile.eachRow`).
    */
  final case class Row(seq: Long, required: Boolean, text: String, logged: Either[String, Logged]) derives CanEqual

  /** The session of the first row of the journal at `path`, read with `readOnly`: for the journal of a probe, whose
    * file name does not hold its session.
    */
  def sessionOf(path: Path): Either[String, SessionId] =
    readOnly(path, SessionId("unknown")).flatMap { file =>
      try Try {
          Using.resource(file.connection.createStatement()) { statement =>
            Using.resource(statement.executeQuery("select session from journal order by seq limit 1")) { rows =>
              Option.when(rows.next())(SessionId(rows.getString(1))).toRight(s"the journal $path has no row")
            }
          }
        }.toEither.left.map(e => s"the read of the journal $path failed: ${e.getMessage}").flatten
      finally file.close()
    }
