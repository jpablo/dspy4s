package dspy4s.harness.host

import dspy4s.core.contracts.{ContextWindowExceededError, LmUsage}
import dspy4s.harness.{
  ChainPlace, CountedRequest, LineKey, MemoryLine, NodeId, Overflow, PieceKey, PieceTokens, SentRequest,
  SessionEstimate,
  Summarized, Support, SystemCount, TokenEstimate, TokenRatio
}
import dspy4s.harness.kernel.*
import dspy4s.harness.host.HostSupport.*

import java.nio.file.{Files, Path}
import java.sql.DriverManager
import scala.jdk.CollectionConverters.*

/** The laws of the journal file of a session (CODE_HARNESS_DESIGN.md, 10.2). */
class SessionFileLaws extends munit.FunSuite:

  /** `n` inputs with `seq` from 0. */
  private def inputs(n: Int): Vector[Logged] =
    Support.logOf(1000L, (0 until n).map(i => Entry.Input(RequestId(s"r$i"), s"text $i", Map.empty, Source.User))*)

  private def open(path: Path, session: SessionId = id(1)): SessionFile =
    SessionFile.open(path, session).fold(e => fail(e), identity)

  test("File: the table memory keeps the first line of a key, keys a line by its digest, and leaves the journal") {
    val first  = LineKey(NodeId(0, 0), "FAKE-DIGEST-0")
    val parent = LineKey(NodeId(1, 0), "FAKE-DIGEST-1")
    withRoot { root =>
      val path = SessionFile.pathOf(root, id(1))
      val file = open(path)
      try
        assertEquals(file.append(inputs(3), flush = true), Right(()))
        val lines = FileLines.open(path, id(1)).fold(e => fail(e), identity)
        try
          assertEquals(lines.newest, 0L)
          assertEquals(
            lines.putAll(Vector(first -> MemoryLine.of("FAKE-FIRST"), parent -> MemoryLine.of("FAKE-PARENT"))),
            1L
          )
          // A write with no new line adds no build number.
          assertEquals(lines.putAll(Vector(first -> MemoryLine.of("FAKE-ANOTHER"))), 1L)
          // The journal still writes while the store has the file open.
          assertEquals(file.append(inputs(5).drop(3), flush = true), Right(()))
        finally lines.close()
        assertEquals(file.readFrom(0), Right(inputs(5)))
      finally file.close()
      val again = FileLines.open(path, id(1)).fold(e => fail(e), identity)
      try
        assertEquals(again.get(first, 1), Some(MemoryLine.of("FAKE-FIRST")))
        assertEquals(again.get(parent, Long.MaxValue), Some(MemoryLine.of("FAKE-PARENT")))
        assertEquals(again.get(first.copy(digest = "FAKE-OTHER"), Long.MaxValue), None)
        assertEquals(again.get(LineKey(NodeId(2, 0), "FAKE-DIGEST-2"), Long.MaxValue), None)
        assertEquals(again.newest, 1L)
      finally again.close()
      val other = FileLines.open(path, id(2)).fold(e => fail(e), identity)
      try
        assertEquals(other.get(first, Long.MaxValue), None)
        assertEquals(other.newest, 0L)
      finally other.close()
    }
  }

  test("File: the table summary keeps the first result of a key, a refusal too, and a reopen reads them") {
    // The prefix summary keeps its summaries in the session file, so a reopen makes no call again (the choice of
    // 2026-12-08).
    withRoot { root =>
      val path = SessionFile.pathOf(root, id(1))
      val file = open(path)
      try
        assertEquals(file.append(inputs(3), flush = true), Right(()))
        val results = FileSummaries.open(path, id(1)).fold(e => fail(e), identity)
        try
          assertEquals(results.get("FAKE-KEY-1"), None)
          results.put("FAKE-KEY-1", Summarized.Made("FAKE-SUMMARY"))
          results.put("FAKE-KEY-1", Summarized.Made("FAKE-ANOTHER"))
          results.put("FAKE-KEY-2", Summarized.Refused)
          // The journal still writes while the store has the file open.
          assertEquals(file.append(inputs(5).drop(3), flush = true), Right(()))
        finally results.close()
        assertEquals(file.readFrom(0), Right(inputs(5)))
      finally file.close()
      val again = FileSummaries.open(path, id(1)).fold(e => fail(e), identity)
      try
        assertEquals(again.get("FAKE-KEY-1"), Some(Summarized.Made("FAKE-SUMMARY")))
        assertEquals(again.get("FAKE-KEY-2"), Some(Summarized.Refused))
        assertEquals(again.get("FAKE-KEY-3"), None)
      finally again.close()
      val other = FileSummaries.open(path, id(2)).fold(e => fail(e), identity)
      try assertEquals(other.get("FAKE-KEY-1"), None)
      finally other.close()
    }
  }

  test("File: the table chain keeps the first move of a place, a reopen reads it, and another version is no link") {
    // The review of 2026-12-09, finding 3: the links of the chain of the prefix summary, so a change of the limit of the
    // tail keeps each stored summary in use.
    val place = ChainPlace.of(3, "FAKE-SUMMARY")
    withRoot { root =>
      val path = SessionFile.pathOf(root, id(1))
      val file = open(path)
      try
        assertEquals(file.append(inputs(3), flush = true), Right(()))
        // The file has a table summary with a result and no table chain, as a file of an older build has.
        val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
        try
          val statement = connection.createStatement()
          try
            statement.execute(
              "create table summary (session text not null, digest text not null, refused integer not null, " +
                "summary text not null, primary key (session, digest))"
            ): Unit
            statement.execute(
              s"insert into summary values ('${id(1).value}', 'FAKE-KEY-OLD', 0, 'FAKE-OLD-SUMMARY')"
            ): Unit
          finally statement.close()
        finally connection.close()
        val results = FileSummaries.open(path, id(1)).fold(e => fail(e), identity)
        try
          assertEquals(results.get("FAKE-KEY-OLD"), Some(Summarized.Made("FAKE-OLD-SUMMARY")))
          assertEquals(results.moveAfter(place), None)
          results.link(place, 5)
          results.link(place, 7)
          results.link(ChainPlace.of(5, "FAKE-SUMMARY"), 9)
          assertEquals(results.moveAfter(place), Some(5))
          // The journal still writes while the store has the file open.
          assertEquals(file.append(inputs(5).drop(3), flush = true), Right(()))
        finally results.close()
        assertEquals(file.readFrom(0), Right(inputs(5)))
      finally file.close()
      val again = FileSummaries.open(path, id(1)).fold(e => fail(e), identity)
      try
        assertEquals(again.moveAfter(place), Some(5))
        assertEquals(again.moveAfter(ChainPlace.of(5, "FAKE-SUMMARY")), Some(9))
        assertEquals(again.moveAfter(ChainPlace.of(3, "FAKE-OTHER")), None)
        assertEquals(again.moveAfter(ChainPlace.of(4, "FAKE-SUMMARY")), None)
      finally again.close()
      val other = FileSummaries.open(path, id(2)).fold(e => fail(e), identity)
      try assertEquals(other.moveAfter(place), None)
      finally other.close()
      // A row of another version gives no link.
      val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
      try
        val statement = connection.createStatement()
        try statement.execute(s"update chain set version = ${FileSummaries.ChainVersion + 1} where covered = 3"): Unit
        finally statement.close()
      finally connection.close()
      val changed = FileSummaries.open(path, id(1)).fold(e => fail(e), identity)
      try
        assertEquals(changed.moveAfter(place), None)
        assertEquals(changed.moveAfter(ChainPlace.of(5, "FAKE-SUMMARY")), Some(9))
      finally changed.close()
    }
  }

  test("File: the table estimate keeps the last value of each model, a reopen reads it, and another version is none") {
    // The review of 2026-12-09, findings 1 and 4: a reopen starts from the estimate of the tokens of the activation
    // before, so the tail of its first turn finds the summaries of the session.
    withRoot { root =>
      val path = SessionFile.pathOf(root, id(1))
      val file = open(path)
      val a    = TokenEstimate.stored(TokenRatio.Measured(3.9), Some(65_536L), 1.0).fold(e => fail(e), identity)
      val b    = TokenEstimate.stored(TokenRatio.Measured(2.0), None, 0.5).fold(e => fail(e), identity)
      // A row of version 3 can hold the start value next to a learned window and part.
      val d = TokenEstimate.stored(TokenRatio.Start, Some(65_536L), 0.5).fold(e => fail(e), identity)
      try
        assertEquals(file.append(inputs(3), flush = true), Right(()))
        // The file has a journal and no table estimate, as a file of an older build has.
        val estimates = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
        try
          assertEquals(estimates.get("fake-a"), None)
          estimates.put("fake-a", TokenEstimate.start)
          estimates.put("fake-a", a)
          estimates.put("fake-b", b)
          estimates.put("fake-d", d)
          // The journal still writes while the store has the file open.
          assertEquals(file.append(inputs(5).drop(3), flush = true), Right(()))
        finally estimates.close()
        assertEquals(file.readFrom(0), Right(inputs(5)))
      finally file.close()
      val again = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
      try
        assertEquals(again.get("fake-a"), Some(a))
        assertEquals(again.get("fake-b"), Some(b))
        assertEquals(again.get("fake-c"), None)
        assertEquals(again.get("fake-d"), Some(d))
      finally again.close()
      val other = FileEstimates.open(path, id(2)).fold(e => fail(e), identity)
      try assertEquals(other.get("fake-a"), None)
      finally other.close()
      // A row of another version, a row with a value out of its bounds, and a row whose kind and ratio do not agree
      // give no value.
      val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
      try
        val statement = connection.createStatement()
        try
          statement.execute(s"update estimate set version = ${FileEstimates.Version + 1} where model = 'fake-a'"): Unit
          statement.execute("update estimate set ratio = 9.0 where model = 'fake-b'"): Unit
          statement.execute("update estimate set ratio = 3.0 where model = 'fake-d'"): Unit
        finally statement.close()
      finally connection.close()
      val changed = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
      try
        assertEquals(changed.get("fake-a"), None)
        assertEquals(changed.get("fake-b"), None)
        assertEquals(changed.get("fake-d"), None)
      finally changed.close()
    }
  }

  test(
    "File: a row of the table estimate of version 1, 2 or 3 gives no value, because its format means another thing"
  ) {
    // The live check of 2026-12-09 (gap A). Version 1 stored the characters of the instructions and the input texts
    // for each prompt token, and not the characters of each message of the request. So a row of version 1 has another
    // meaning, and a reopen must not read it.
    withRoot { root =>
      val path   = SessionFile.pathOf(root, id(1))
      val file   = open(path)
      val stored = TokenEstimate.stored(TokenRatio.Measured(2.26), None, 1.0).fold(e => fail(e), identity)
      try
        assertEquals(file.append(inputs(1), flush = true), Right(()))
        val first = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
        try first.put("fake-a", stored)
        finally first.close()
      finally file.close()
      val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
      try
        val statement = connection.createStatement()
        try statement.execute("update estimate set version = 1 where model = 'fake-a'"): Unit
        finally statement.close()
      finally connection.close()
      val again = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
      try assertEquals(again.get("fake-a"), None, "the value of a row of version 1")
      finally again.close()
      // A row of version 2 does not tell the start value, and a row of version 3 has no system piece
      // (`FileEstimates.Version`). So a reopen does not read them either.
      Vector(2, 3).foreach { old =>
        val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
        try
          val statement = connection.createStatement()
          try statement.execute(s"update estimate set version = $old where model = 'fake-a'"): Unit
          finally statement.close()
        finally connection.close()
        val reopened = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
        try assertEquals(reopened.get("fake-a"), None, s"the value of a row of version $old")
        finally reopened.close()
      }
    }
  }

  test(
    "File: a table estimate of version 2 has no column kind, so the open makes it again, and its rows give no value"
  ) {
    // The decision of 2026-12-10. A row of version 2 does not tell if its ratio is the start value or a measure. So a
    // reopen does not read it, and the model starts at the start value.
    withRoot { root =>
      val path = SessionFile.pathOf(root, id(1))
      val file = open(path)
      try assertEquals(file.append(inputs(1), flush = true), Right(()))
      finally file.close()
      val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
      try
        val statement = connection.createStatement()
        try
          statement.execute(
            "create table estimate (session text not null, model text not null, version integer not null, " +
              "ratio real not null, window_tokens integer, part real not null, primary key (session, model))"
          ): Unit
          statement.execute(s"insert into estimate values ('${id(1).value}', 'fake-a', 2, 3.9, 65536, 1.0)"): Unit
        finally statement.close()
      finally connection.close()
      val estimates = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
      try
        assertEquals(estimates.get("fake-a"), None, "the value of a row of version 2")
        // The new table takes the rows of this build.
        val measured = TokenEstimate.stored(TokenRatio.Measured(3.9), None, 1.0).fold(e => fail(e), identity)
        estimates.put("fake-a", measured)
        assertEquals(estimates.get("fake-a"), Some(measured))
      finally estimates.close()
      // A row with the column kind and the version 2 gives no value too: the version of the row decides, and not only
      // the columns of the table.
      val older = DriverManager.getConnection(s"jdbc:sqlite:$path")
      try
        val statement = older.createStatement()
        try statement.execute("update estimate set version = 2 where model = 'fake-a'"): Unit
        finally statement.close()
      finally older.close()
      val again = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
      try assertEquals(again.get("fake-a"), None, "the value of a row of version 2 in a table with the column kind")
      finally again.close()
    }
  }

  test(
    "File: a table estimate of version 3 has no column system_digest, so the open makes it again, and its rows give no value"
  ) {
    // CODE_HARNESS_CONTEXT.md, 8.5: a row of version 3 has no system piece, so a reopen does not read it.
    withRoot { root =>
      val path = SessionFile.pathOf(root, id(1))
      val file = open(path)
      try assertEquals(file.append(inputs(1), flush = true), Right(()))
      finally file.close()
      val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
      try
        val statement = connection.createStatement()
        try
          statement.execute(
            "create table estimate (session text not null, model text not null, version integer not null, " +
              "kind text not null, ratio real, window_tokens integer, part real not null, primary key (session, model))"
          ): Unit
          statement.execute(
            s"insert into estimate values ('${id(1).value}', 'fake-a', 3, 'measure', 3.9, 65536, 1.0)"
          ): Unit
        finally statement.close()
      finally connection.close()
      val estimates = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
      try
        assertEquals(estimates.get("fake-a"), None, "the value of a row of version 3")
        val measured = TokenEstimate.stored(TokenRatio.Measured(3.9), None, 1.0).fold(e => fail(e), identity)
        estimates.put("fake-a", measured)
        assertEquals(estimates.get("fake-a"), Some(measured))
      finally estimates.close()
    }
  }

  test("File: the table piece_tokens keeps the counts of each model, a reopen reads them, and a count never changes") {
    // CODE_HARNESS_CONTEXT.md, 8.5, layer 1 and invariant I2: a reopen starts from the counts of the pieces and the
    // system piece of the activation before.
    withRoot { root =>
      val path   = SessionFile.pathOf(root, id(1))
      val file   = open(path)
      val system = PieceKey.of("fake-a", "S" * 4_000)
      val piece  = PieceKey.of("fake-a", "P" * 900)
      val pieces = PieceTokens.stored(Vector(system -> 1_142L, piece -> 300L)).fold(e => fail(e), identity)
      val value  = TokenEstimate.stored(TokenRatio.Measured(3.5), None, 1.0, Some(system), pieces)
        .fold(e => fail(e), identity)
      try
        assertEquals(file.append(inputs(1), flush = true), Right(()))
        val estimates = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
        try
          estimates.put("fake-a", value)
          estimates.putPieces("fake-a", Map(system -> 1_142L, piece -> 300L))
          estimates.putPieces("fake-b", Map(PieceKey.of("fake-b", "T" * 5_000) -> 1_000L))
          // I2: a second count of a key keeps the first count.
          estimates.putPieces("fake-a", Map(system -> 9_999L))
        finally estimates.close()
      finally file.close()
      val again = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
      try
        assertEquals(again.get("fake-a"), Some(value))
        assertEquals(again.get("fake-a").flatMap(_.systemCount), Some(SystemCount(4_000, 1_142L)))
        // fake-b has counts and no row in the table estimate, so it has no value.
        assertEquals(again.get("fake-b"), None)
      finally again.close()
      // Another session of the file has its own counts: none here.
      val other = FileEstimates.open(path, id(2)).fold(e => fail(e), identity)
      try
        assertEquals(other.get("fake-a"), None)
        val plain = TokenEstimate.stored(TokenRatio.Measured(3.5), None, 1.0).fold(e => fail(e), identity)
        other.put("fake-a", plain)
        assertEquals(other.get("fake-a"), Some(plain))
      finally other.close()
      // A row of another version, a row that is not a key and a count below 1 give no count. The other rows stay.
      val session    = id(1).value
      val version    = FileEstimates.Version
      val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
      try
        val statement = connection.createStatement()
        try
          statement.execute(s"update piece_tokens set version = ${version + 1} where chars = 900"): Unit
          statement.execute(
            s"insert into piece_tokens values ('$session', 'fake-a', $version, 500, 'not-a-digest', 10)"
          ): Unit
          statement.execute(
            s"insert into piece_tokens values ('$session', 'fake-a', $version, 600, '${"a" * 64}', 0)"
          ): Unit
        finally statement.close()
      finally connection.close()
      val changed = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
      try
        val read = changed.get("fake-a").getOrElse(fail("no value of fake-a"))
        assertEquals((read.pieces.size, read.pieces.get(system), read.pieces.get(piece)), (1, Some(1_142L), None))
      finally changed.close()
      // A row whose system piece is not a key, or has only one of its two columns, gives no value.
      Vector(
        "update estimate set system_digest = 'not-a-digest' where model = 'fake-a'",
        "update estimate set system_digest = null where model = 'fake-a'"
      ).foreach { update =>
        val broken = DriverManager.getConnection(s"jdbc:sqlite:$path")
        try
          val statement = broken.createStatement()
          try statement.execute(update): Unit
          finally statement.close()
        finally broken.close()
        val read = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
        try assertEquals(read.get("fake-a"), None, update)
        finally read.close()
      }
    }
  }

  test("File: a reopen of a stored start value lets the first record of the next activation take its place") {
    // The decision of 2026-12-10. An overflow with counts and no measure, before the first record, stores the start
    // value next to a window. After a reopen, the first record takes the place of the start value, also in the
    // tolerance of 10 percent of it.
    withRoot { root =>
      val path     = SessionFile.pathOf(root, id(1))
      val file     = open(path)
      val text     = "This model's maximum context length is 65536 tokens. However, you requested 70000 tokens."
      val overflow = Overflow.of(ContextWindowExceededError(text), None).getOrElse(fail("no overflow"))
      try
        assertEquals(file.append(inputs(1), flush = true), Right(()))
        val first = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
        try SessionEstimate(first).overflowed("fake-a", overflow): Unit
        finally first.close()
        val again = FileEstimates.open(path, id(1)).fold(e => fail(e), identity)
        try
          val estimate = SessionEstimate(again)
          assertEquals(estimate.of("fake-a").ratio, TokenRatio.Start)
          assertEquals(estimate.of("fake-a").window, Some(65_536L))
          estimate.observed(
            "fake-a",
            CountedRequest.of(SentRequest(Vector.empty, None, 38_000L), LmUsage(promptTokens = 10_000L))
          ): Unit
          estimate.pin()
          assertEquals(
            again.get("fake-a").map(v => (v.ratio, v.window)),
            Some((TokenRatio.Measured(3.8), Some(65_536L)))
          )
        finally again.close()
      finally file.close()
    }
  }

  test("File: each write of new lines gets the next build number, and get reads only the lines up to a number") {
    val key = (k: Int) => LineKey(NodeId(0, k.toLong), s"FAKE-DIGEST-$k")
    withRoot { root =>
      val path  = SessionFile.pathOf(root, id(1))
      val file  = open(path)
      val lines = FileLines.open(path, id(1)).fold(e => fail(e), identity)
      try
        assertEquals(lines.putAll(Vector(key(0) -> MemoryLine.of("FAKE-ZERO"))), 1L)
        assertEquals(lines.putAll(Vector.empty), 1L)
        assertEquals(lines.putAll(Vector(key(0) -> MemoryLine.of("FAKE-X"), key(1) -> MemoryLine.of("FAKE-ONE"))), 2L)
        assertEquals(lines.get(key(0), 1), Some(MemoryLine.of("FAKE-ZERO")))
        assertEquals(lines.get(key(1), 1), None)
        assertEquals(lines.get(key(1), 2), Some(MemoryLine.of("FAKE-ONE")))
        assertEquals(lines.get(key(0), 0), None)
      finally
        lines.close()
        file.close()
    }
  }

  test("File: a session file from before the column build opens, and its lines have the build number 0") {
    val old = LineKey(NodeId(0, 0), "FAKE-DIGEST-0")
    val add = LineKey(NodeId(0, 1), "FAKE-DIGEST-1")
    withRoot { root =>
      val path = SessionFile.pathOf(root, id(1))
      Files.createDirectories(path.getParent): Unit
      val connection = DriverManager.getConnection(s"jdbc:sqlite:$path")
      try
        val statement = connection.createStatement()
        try
          statement.execute(
            "create table memory (session text not null, level integer not null, idx integer not null, " +
              "digest text not null, line text not null, primary key (session, level, idx, digest))"
          ): Unit
          statement.execute(s"insert into memory values ('${id(1).value}', 0, 0, 'FAKE-DIGEST-0', 'FAKE-OLD')"): Unit
        finally statement.close()
      finally connection.close()
      // A reader keeps the table as it is.
      val reader = FileLines.readOnly(path, id(1)).fold(e => fail(e), identity)
      try
        assertEquals(reader.get(old, 0), Some(MemoryLine.of("FAKE-OLD")))
        assertEquals(reader.newest, 0L)
      finally reader.close()
      val lines = FileLines.open(path, id(1)).fold(e => fail(e), identity)
      try
        assertEquals(lines.get(old, 0), Some(MemoryLine.of("FAKE-OLD")))
        assertEquals(lines.newest, 0L)
        assertEquals(lines.putAll(Vector(add -> MemoryLine.of("FAKE-NEW"))), 1L)
        assertEquals(lines.get(add, 0), None)
        assertEquals(lines.get(add, 1), Some(MemoryLine.of("FAKE-NEW")))
      finally lines.close()
    }
  }

  test("File: the file of a session is <root>/sessions/<id>.db") {
    withRoot { root =>
      assertEquals(SessionFile.pathOf(root, id(1)), root.resolve("sessions").resolve("fake-session-1.db"))
    }
  }

  test("File: readOnly of a closed journal and of a closed catalog makes no file, and it reads their rows") {
    withRoot { root =>
      val path = SessionFile.pathOf(root, id(1))
      val log  = inputs(3)
      val file = open(path)
      assertEquals(file.append(log, flush = true), Right(()))
      file.close()
      val catalog = Catalog.open(Catalog.pathOf(root)).fold(e => fail(e), identity)
      assertEquals(catalog.put(catalogRow(id(1))(log)), Right(()))
      catalog.close()
      val before = Files.walk(root).iterator().asScala.map(root.relativize).toSet
      val reader = SessionFile.readOnly(path, id(1)).fold(e => fail(e), identity)
      try assertEquals(reader.readFrom(0), Right(log))
      finally reader.close()
      val rows = Catalog.readOnly(Catalog.pathOf(root)).fold(e => fail(e), identity)
      try assertEquals(rows.rows.map(_.session), Vector(id(1)))
      finally rows.close()
      assertEquals(Files.walk(root).iterator().asScala.map(root.relativize).toSet, before)
    }
  }

  test("File: readOnly of a journal whose writer is open sees each commit of the writer") {
    withRoot { root =>
      val path   = SessionFile.pathOf(root, id(1))
      val log    = inputs(4)
      val writer = open(path)
      try
        assertEquals(writer.append(log.take(2), flush = false), Right(()))
        val reader = SessionFile.readOnly(path, id(1)).fold(e => fail(e), identity)
        try
          assertEquals(reader.readFrom(0), Right(log.take(2)))
          assertEquals(writer.append(log.drop(2), flush = false), Right(()))
          assertEquals(reader.readFrom(0), Right(log))
        finally reader.close()
      finally writer.close()
    }
  }

  test("File: append and readFrom give the rows in the order of seq, and a new open of the file reads the same rows") {
    withRoot { root =>
      val path = SessionFile.pathOf(root, id(1))
      val log  = inputs(5)
      val file = open(path)
      assertEquals(file.append(log.take(2), flush = false), Right(()))
      assertEquals(file.append(log.drop(2), flush = true), Right(()))
      assertEquals(file.readFrom(0), Right(log))
      assertEquals(file.readFrom(3), Right(log.drop(3)))
      file.close()
      val again = open(path)
      try assertEquals(again.readFrom(0), Right(log))
      finally again.close()
    }
  }

  test("File: lastOfKind gives the last row of a case up to a seq, and a text with the key of the case is no match") {
    // The key of `Activated` in a text: the codec puts a backslash before each quote, so the row is not an `Activated`.
    val fake = """FAKE "entry":{"Activated": FAKE"""
    val log  = Support.logOf(
      1000L,
      Entry.Activated(Versions("FAKE-1", "1"), Support.config()),
      Entry.Input(RequestId("r1"), fake, Map.empty, Source.User),
      Entry.TurnStarted,
      Entry.Activated(Versions("FAKE-2", "1"), Support.config()),
      Entry.Input(RequestId("r2"), fake, Map.empty, Source.User)
    )
    withRoot { root =>
      val file = open(SessionFile.pathOf(root, id(1)))
      try
        assertEquals(file.append(log, flush = true), Right(()))
        def last(kind: String, upTo: Long) = file.lastOfKind(kind, upTo).fold(e => fail(e), _.map(_.seq))
        assertEquals(last("Activated", 2L), Some(0L))
        assertEquals(last("Activated", 3L), Some(3L))
        assertEquals(last("Activated", 100L), Some(3L))
        assertEquals(last("Activated", -1L), None)
        assertEquals(last("Input", 3L), Some(1L))
        assertEquals(last("Ended", 100L), None)
        assertEquals(file.lastOfKind("Activated", 2L).map(_.flatMap(_.logged.toOption)), Right(log.headOption))
      finally file.close()
    }
  }

  test("File: a commit with a seq that the file has fails and adds none of its rows, so a stale writer adds nothing") {
    withRoot { root =>
      val log  = inputs(4)
      val file = open(SessionFile.pathOf(root, id(1)))
      try
        assertEquals(file.append(log.take(3), flush = false), Right(()))
        assert(file.append(log.slice(2, 4), flush = false).isLeft)
        assertEquals(file.readFrom(0), Right(log.take(3)))
      finally file.close()
    }
  }

  test("File: a commit with a flush runs with synchronous FULL, and a commit with no flush with NORMAL") {
    withRoot { root =>
      val file = open(SessionFile.pathOf(root, id(1)))
      try
        assertEquals(file.append(inputs(1), flush = true), Right(()))
        assertEquals(file.lastSynchronous, "2")
        assertEquals(file.append(inputs(2).drop(1), flush = false), Right(()))
        assertEquals(file.lastSynchronous, "1")
      finally file.close()
    }
  }

  test("File: the file uses WAL and synchronous NORMAL, also after a commit with a flush") {
    withRoot { root =>
      val file = open(SessionFile.pathOf(root, id(1)))
      try
        assertEquals(file.setting("journal_mode").toLowerCase, "wal")
        assertEquals(file.append(inputs(1), flush = true), Right(()))
        // SQLite gives 1 for NORMAL.
        assertEquals(file.setting("synchronous"), "1")
      finally file.close()
    }
  }

  test("File: each row holds its session, so a copy of the file holds the same journal only for that session") {
    withRoot { root =>
      val path = SessionFile.pathOf(root, id(1))
      val log  = inputs(3)
      val file = open(path)
      assertEquals(file.append(log, flush = true), Right(()))
      file.close()
      val copy = Files.copy(path, root.resolve("copy.db"))
      val same = open(copy)
      try assertEquals(same.readFrom(0), Right(log))
      finally same.close()
      val other = open(copy, id(2))
      try assertEquals(other.readFrom(0), Right(Vector.empty))
      finally other.close()
    }
  }

  test("File: a row that does not decode is skipped when it is not required, stops the read when it is required, " +
    "and lastSeq counts it") {
    withRoot { root =>
      val path = SessionFile.pathOf(root, id(1))
      val file = open(path)
      try
        assertEquals(file.lastSeq, -1L)
        assertEquals(file.append(inputs(2), flush = true), Right(()))
        // A row of a later build: its entry is not a `Logged` of this build.
        def insert(seq: Long, required: Boolean): Unit =
          val c = DriverManager.getConnection(s"jdbc:sqlite:$path")
          try
            val st = c.prepareStatement("insert into journal (session, seq, required, entry) values (?, ?, ?, ?)")
            st.setString(1, id(1).value)
            st.setLong(2, seq)
            st.setBoolean(3, required)
            st.setString(4, "{\"FakeLaterEntry\": {}}")
            st.executeUpdate(): Unit
          finally c.close()
        insert(2L, required = false)
        assertEquals(file.readFrom(0), Right(inputs(2)))
        assertEquals(file.lastSeq, 2L)
        insert(3L, required = true)
        assert(file.readFrom(0).isLeft)
      finally file.close()
    }
  }

  test("File: open of a file that is not a journal gives an error") {
    withRoot { root =>
      val path = Files.createDirectories(root.resolve("sessions")).resolve("fake-session-1.db")
      Files.writeString(path, "FAKE-NOT-SQLITE"): Unit
      assert(SessionFile.open(path, id(1)).isLeft)
    }
  }
