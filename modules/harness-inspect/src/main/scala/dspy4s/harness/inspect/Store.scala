package dspy4s.harness.inspect

import dspy4s.harness.host.{Catalog, CatalogRow, ExchangeFile, SessionFile, catalogRow}
import dspy4s.harness.kernel.{Entry, Logged, SessionId}

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*
import scala.util.{Try, Using}

/** The files of the root `root` of a host, for the inspector (docs/code-harness/OBSERVABILITY.md, 5.1). It only reads:
  * a journal and the catalog open with `mode=ro`, and an exchange file is a plain read. Each call opens its file and
  * closes it again, so the inspector holds no connection while it waits. Only `journal` gives an open file to its
  * caller, and the caller closes it.
  */
final class Store(val root: Path):

  /** The sessions, the newest first: the rows of the catalog, and the fold of each journal that the catalog does not
    * have. An older catalog row gets its turn count from its journal (10.2).
    */
  def sessions: Vector[CatalogRow] =
    val listed = Catalog.readOnly(Catalog.pathOf(root)).toOption.fold(Vector.empty[CatalogRow]) { catalog =>
      try Try(catalog.rows).getOrElse(Vector.empty)
      finally catalog.close()
    }
    val known  = listed.map(_.session).toSet
    val folded = journals.filterNot(known).flatMap(id =>
      journalRow(id)
    )
    val counted = listed.map { row =>
      if row.turns.isDefined then row
      else row.copy(turns = opened(SessionFile.pathOf(root, row.session), row.session)(_.turnCount).toOption)
    }
    (counted ++ folded).sorted(using CatalogRow.newestFirst)

  /** The row of `session`: its row in the catalog, else the fold of its journal. */
  def row(session: SessionId): Option[CatalogRow] =
    val listed = Catalog.readOnly(Catalog.pathOf(root)).toOption.flatMap { catalog =>
      try Try(catalog.row(session)).toOption.flatten
      finally catalog.close()
    }
    listed.orElse(journalRow(session))

  private def journalRow(session: SessionId): Option[CatalogRow] =
    val fold = catalogRow(session)
    var acc  = fold.initial
    opened(SessionFile.pathOf(root, session), session) { file =>
      file.eachRow(0L)(row => row.logged.foreach(entry => acc = fold.step(acc, entry))).map(_ => fold.done(acc))
    }.toOption

  /** The ids of the journals of the root, from their file names. */
  def journals: Vector[SessionId] =
    Catalog.journalFiles(SessionFile.folderOf(root)).getOrElse(Vector.empty)
      .map(_.getFileName.toString.stripSuffix(".db")).filter(SessionId.valid).map(SessionId(_))

  /** True when `session` has a journal under the root. */
  def has(session: SessionId): Boolean = Files.isRegularFile(SessionFile.pathOf(root, session))

  /** The rows of the journal of `session` from `from` on. */
  def rows(session: SessionId, from: Long): Either[String, Vector[SessionFile.Row]] =
    read(SessionFile.pathOf(root, session), session, from)

  /** The journal of `session`, open to read with `mode=ro`, or the error of its open. The caller gives its rows to a
    * function with `SessionFile.eachRow`, and then it closes the file. So a reply finds an error of the open before it
    * sends its headers, and it does not hold all the rows (5.5).
    */
  def journal(session: SessionId): Either[String, SessionFile] =
    SessionFile.readOnly(SessionFile.pathOf(root, session), session)

  /** The last `count` rows of the journal of `session` at most, with the `seq` where the read starts: `count` before
    * the end, or 0. The writer gives the entries the `seq` 0, 1, 2 and on, so the journal has that many rows before the
    * read. The read finds the end with `SessionFile.lastSeq`, so it reads no row before its start.
    */
  def last(session: SessionId, count: Int): Either[String, (Long, Vector[SessionFile.Row])] =
    opened(SessionFile.pathOf(root, session), session) { file =>
      Try(file.lastSeq).toEither.left.map(e => s"the read of the journal ${file.path} failed: ${e.getMessage}")
        .flatMap { end =>
          val from = (end + 1 - count).max(0L)
          file.rows(from).map(from -> _)
        }
    }

  /** The last `Activated` of the journal of `session` with a `seq` up to `upTo`, or none (5.8). The read does not
    * decode the rows between them (`SessionFile.lastOfKind`).
    */
  def activation(session: SessionId, upTo: Long): Option[SessionFile.Row] =
    opened(SessionFile.pathOf(root, session), session)(_.lastOfKind("Activated", upTo)).toOption.flatten

  /** The last `PromptRecorded` of the journal of `session` with a `seq` up to `upTo`, or none
    * (docs/code-harness/PROMPT_PARTS.md, 4.5). The read does not decode the rows between them.
    */
  def record(session: SessionId, upTo: Long): Option[PromptRecord] =
    opened(SessionFile.pathOf(root, session), session)(_.lastOfKind("PromptRecorded", upTo)).toOption.flatten
      .flatMap(row =>
        row.logged.toOption.collect { case Logged(seq, _, Entry.PromptRecorded(fields)) => PromptRecord(seq, fields) }
      )

  /** The exchanges of `session` and the size of its exchange file. */
  def exchanges(session: SessionId): (Vector[Exchange], Long) = Exchanges.read(ExchangeFile.pathOf(root, session))

  /** The size of the exchange file of `session`, or 0 with no file. */
  def exchangeSize(session: SessionId): Long =
    Try(Files.size(ExchangeFile.pathOf(root, session))).getOrElse(0L)

  /** The names of the probes of `session`: the journals `<root>/probes/<session>.<cell>.<n>.db`. */
  def probes(session: SessionId): Vector[String] =
    probeNames.filter(_.startsWith(s"${session.value}."))

  /** The session and the rows of the journal of the probe `name`, or an error for a name with no journal. */
  def probe(name: String): Either[String, (SessionId, Vector[SessionFile.Row])] =
    if !probeNames.contains(name) then Left(s"no probe $name")
    else
      val path = probesFolder.resolve(s"$name.db")
      SessionFile.sessionOf(path).flatMap(session => read(path, session, 0L).map(session -> _))

  /** True when `name` names a probe journal under the root. */
  def hasProbe(name: String): Boolean = probeNames.contains(name)

  private def probesFolder: Path = root.resolve("probes")

  private def probeNames: Vector[String] =
    if !Files.isDirectory(probesFolder) then Vector.empty
    else
      Try(Using.resource(Files.list(probesFolder))(_.iterator().asScala.toVector)).getOrElse(Vector.empty)
        .map(_.getFileName.toString).filter(_.endsWith(".db")).map(_.stripSuffix(".db"))
        .filter(name => name.nonEmpty && name.forall(c => c.isLetterOrDigit || c == '.' || c == '-' || c == '_'))
        .filterNot(_.contains("..")).sorted

  private def read(path: Path, session: SessionId, from: Long): Either[String, Vector[SessionFile.Row]] =
    opened(path, session)(_.rows(from))

  /** The result of `use` on the journal at `path`, open to read for this call only. */
  private def opened[A](path: Path, session: SessionId)(use: SessionFile => Either[String, A]): Either[String, A] =
    SessionFile.readOnly(path, session).flatMap { file =>
      try use(file)
      finally file.close()
    }
