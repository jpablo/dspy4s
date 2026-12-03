package dspy4s.harness.cli

import dspy4s.harness.Support
import dspy4s.harness.host.{CatalogRow, LocalHost, SessionFile, SessionStatus}
import dspy4s.harness.host.HostSupport.{config, id, withRoot}
import dspy4s.harness.kernel.*

import java.nio.file.{Files, Path}
import java.time.ZoneOffset
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** The laws of the list of the sessions of a root, and of the session of `--session` (CODE_HARNESS_DESIGN.md, 10.2 and
  * 10.6).
  */
class ListLaws extends munit.FunSuite:

  private val home = Path.of("/fake/home")
  private val cwd  = Path.of("/fake/work")

  private def row(n: Int, lastAt: Long, status: SessionStatus, first: String): CatalogRow =
    CatalogRow(SessionId(s"fake-session-$n"), Owner.User, None, status, 3L, s"/fake/work-$n", lastAt, first)

  test("List: the list and the card of the controller give the same status words") {
    val words = Vector(
      SessionStatus.Idle                                    -> "idle",
      SessionStatus.InTurn                                  -> "in a turn",
      SessionStatus.Stopping                                -> "stopping",
      SessionStatus.Releasing                               -> "releasing",
      SessionStatus.Ended(SessionOutcome.Merged)            -> "ended (merged)",
      SessionStatus.Ended(SessionOutcome.Abandoned("FAKE")) -> "ended (abandoned)"
    )
    words.foreach { (status, word) =>
      val one    = row(1, 1000L, status, "FAKE")
      val listed = SessionList.of(Vector(one), Vector.empty, home, 1000L, ZoneOffset.UTC)
      assertEquals(dspy4s.harness.host.HostSessions.cardOf(one).status, word)
      assertEquals(listed.map(_.status), Vector(Option.when(status != SessionStatus.Idle)(word)))
    }
  }

  /** The text of `--list --all` of `root`. */
  private def listAll(root: Path): Either[String, String] =
    Cli.listText(CliArgs(cwd, root, None, list = true, all = true), home, 1000L, ZoneOffset.UTC)

  private def journal(root: Path, session: SessionId, first: String): Unit =
    val file = SessionFile.open(SessionFile.pathOf(root, session), session).fold(e => fail(e), identity)
    val log  = Support.logOf(
      1000L,
      Entry.Activated(Support.versions, config()),
      Entry.Input(RequestId("r1"), first, Map.empty, Source.User)
    )
    try assertEquals(file.append(log, flush = true), Right(()))
    finally file.close()

  test("CLI: parse reads --list, which is off by default, and the usage names it") {
    assertEquals(CliArgs.parse(Vector("--list"), home, cwd).map(_.list), Right(true))
    assertEquals(CliArgs.parse(Vector.empty, home, cwd).map(_.list), Right(false))
    assert(CliArgs.usage.contains("--list"), CliArgs.usage)
  }

  test("CLI: parse reads --all with --list or --resume, and --resume with no other way to open a session") {
    assertEquals(CliArgs.parse(Vector("--list", "--all"), home, cwd).map(c => (c.list, c.all)), Right((true, true)))
    assertEquals(CliArgs.parse(Vector("--resume"), home, cwd).map(c => (c.resume, c.all)), Right((true, false)))
    assertEquals(
      CliArgs.parse(Vector("--resume", "--all", "/x"), home, cwd).map(c => (c.all, c.scope)),
      Right((true, Path.of("/x")))
    )
    assertEquals(CliArgs.parse(Vector("--list", "/x"), home, cwd).map(_.scope), Right(Path.of("/x")))
    Vector(
      Vector("--all"),
      Vector("--resume", "--session", "s1"),
      Vector("--resume", "--controller"),
      Vector("--resume", "--list"),
      Vector("--resume", "--script"),
      Vector("--inspect", "--resume"),
      Vector("--inspect", "--all")
    ).foreach(args => assert(CliArgs.parse(args, home, cwd).isLeft, args.toString))
    assert(CliArgs.usage.contains("--resume") && CliArgs.usage.contains("--all"), CliArgs.usage)
  }

  test("CLI: resolveSession takes an exact id or a unique start, and gives an error for none, more, or no text") {
    val ids = Vector(1, 12, 2).map(n => SessionId(s"fake-session-$n"))
    assertEquals(resolveSession(ids, "fake-session-1"), Right(SessionId("fake-session-1")))
    assertEquals(resolveSession(ids, "fake-session-12"), Right(SessionId("fake-session-12")))
    assertEquals(resolveSession(ids, "fake-session-2"), Right(SessionId("fake-session-2")))
    assert(resolveSession(ids, "fake-session").left.exists(_.contains("3 sessions")))
    assert(resolveSession(ids, "FAKE-NOTHING").left.exists(_.contains("No session")))
    // An empty id, for example from a shell variable with no value, opens no session.
    Vector("", "  ").foreach(text => assert(resolveSession(ids.take(1), text).isLeft, text))
  }

  test("CLI: journals gives the session of each journal file, with no catalog and no other file") {
    withRoot { root =>
      journal(root, id(1), "FAKE-FIRST-MESSAGE")
      // A list makes the catalog, and its removal loses nothing.
      assert(listAll(root).isRight)
      Files.delete(root.resolve("catalog.db"))
      val folder = SessionFile.folderOf(root)
      Files.writeString(folder.resolve("x.db-wal"), ""): Unit
      Files.writeString(folder.resolve("x.lock"), ""): Unit
      Files.createDirectories(folder.resolve("d.db")): Unit
      assertEquals(LocalHost.journals(root), Right(Vector(id(1))))
      assertEquals(LocalHost.journals(root.resolve("FAKE-NO-ROOT")), Right(Vector.empty))
    }
  }

  test("CLI: listText and journals give an error, not an exception, for a folder that they cannot read") {
    withRoot { root =>
      journal(root, id(1), "FAKE-FIRST-MESSAGE")
      val folder = SessionFile.folderOf(root)
      assert(folder.toFile.setReadable(false))
      try
        assert(listAll(root).isLeft)
        assert(LocalHost.journals(root).isLeft)
      finally folder.toFile.setReadable(true): Unit
    }
  }

  test("CLI: listText reads the sessions of a root, with the first message of each journal, and names a bad file") {
    withRoot { root =>
      journal(root, id(1), "FAKE-FIRST-MESSAGE")
      Files.writeString(SessionFile.pathOf(root, SessionId("fake-bad")), "FAKE-NOT-A-JOURNAL"): Unit
      val text = listAll(root).fold(e => fail(e), identity)
      assert(text.contains("fake-ses  ") && text.contains("FAKE-FIRST-MESSAGE"), text)
      assert(text.contains("fake-bad.db"), text)
    }
  }

  test("CLI: listText without --all lists the folder of the client, and its hints name the root") {
    withRoot { root =>
      journal(root, id(1), "FAKE-FIRST-MESSAGE")
      val folders                   = Cli.listedOf(root, home, 1000L, ZoneOffset.UTC).map(_._1.map(_.folder))
      val folder                    = folders.toOption.flatMap(_.headOption).getOrElse(fail(folders.toString))
      def text(scope: Path): String =
        Cli.listText(CliArgs(scope, root, None, list = true), home, 1000L, ZoneOffset.UTC).fold(e => fail(e), identity)
      val here = text(Path.of(folder))
      assert(here.startsWith(s"Sessions in $folder, the newest first:"), here)
      assert(here.contains("FAKE-FIRST-MESSAGE"), here)
      val elsewhere = text(cwd)
      assert(elsewhere.startsWith("No session of the root is in /fake/work."), elsewhere)
      assert(elsewhere.contains("1 session is in 1 other folder."), elsewhere)
      assert(elsewhere.contains(s"${Back.shell(Vector("--root", root.toString))} --session ID"), elsewhere)
    }
  }

  test("CLI: listText makes no file in a root that has no sessions") {
    withRoot { root =>
      val empty = root.resolve("FAKE-NO-ROOT")
      assert(listAll(empty).exists(_.contains("no session")))
      assert(!Files.exists(empty), "the list made the folder of the root")
      assert(listAll(root).exists(_.contains("no session")))
      assertEquals(Using.resource(Files.list(root))(_.iterator().asScala.toVector), Vector.empty)
    }
  }
