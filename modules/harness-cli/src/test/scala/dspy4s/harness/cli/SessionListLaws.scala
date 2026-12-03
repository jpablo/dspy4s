package dspy4s.harness.cli

import dspy4s.harness.host.{CatalogRow, SessionStatus}
import dspy4s.harness.kernel.{Ledger, Owner, SessionId, SessionOutcome}
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}

import java.nio.file.Path
import java.time.{LocalDateTime, ZoneOffset}

/** The laws of the list of the sessions of `--list` and of the picker (the request of 2026-12-03): short ids, relative
  * times, the folder of the client first, and each folder with `--all`.
  */
class SessionListLaws extends ScalaCheckSuite:

  private val home = Path.of("/fake/home")
  private val zone = ZoneOffset.UTC
  // 2026-12-03 09:00 UTC.
  private val now    = LocalDateTime.of(2026, 12, 3, 9, 0).toInstant(zone).toEpochMilli
  private val minute = 60_000L
  private val hour   = 60 * minute
  private val day    = 24 * hour

  private def row(id: String, folder: String, at: Long, first: String, status: SessionStatus = SessionStatus.Idle)
      : CatalogRow =
    CatalogRow(SessionId(id), Owner.User, None, status, 3L, folder, at, first)

  private def listed(rows: CatalogRow*): Vector[Listed] = SessionList.of(rows.toVector, Vector.empty, home, now, zone)

  /** Ids from a small alphabet, so one id is often the start of another. */
  private val ids: Gen[Vector[SessionId]] =
    Gen.listOf(Gen.choose(1, 14).flatMap(n => Gen.listOfN(n, Gen.oneOf('a', 'b', '-')).map(_.mkString)))
      .map(_.distinct.map(SessionId(_)).toVector)

  property(
    "Session list: --session finds each session by its short id, which starts the id and has 8 characters or more"
  ) {
    Prop.forAll(ids) { all =>
      val shorts = SessionList.shortIds(all)
      all.foreach { id =>
        val short = shorts(id)
        assert(id.value.startsWith(short), s"$short of ${id.value}")
        assert(short.length >= id.value.length.min(SessionList.ShortLength), s"$short of ${id.value}")
        assertEquals(resolveSession(all, short), Right(id), s"$short of ${id.value} among $all")
      }
    }
  }

  property("Session list: a short id is unique also among the journals that do not open") {
    Prop.forAll(ids, ids) { (good, bad) =>
      val rows   = good.map(id => row(id.value, "/x", now, "m"))
      val shorts = SessionList.of(rows, bad, home, now, zone).map(l => l.id -> l.short)
      shorts.foreach { (id, short) =>
        assertEquals(resolveSession((good ++ bad).distinct, short), Right(id), s"$short of ${id.value}")
      }
    }
  }

  test(
    "Session list: a short id has 8 characters when they are enough, and an id of 12 characters or fewer stays whole"
  ) {
    val a      = SessionId("c97a2f43-4d1d-4506-ad57-f6533ab53aec")
    val b      = SessionId("c97a2f43-9999-4506-ad57-f6533ab53aec")
    val c      = SessionId("5e29f6ba-7fb6-435c-8cd6-2fcdd145715b")
    val shorts = SessionList.shortIds(Vector(a, b, c, SessionId("controller")))
    assertEquals(shorts(c), "5e29f6ba")
    assertEquals(shorts(a), "c97a2f43-4")
    assertEquals(shorts(b), "c97a2f43-9")
    assertEquals(shorts(SessionId("controller")), "controller")
  }

  test("Session list: the time of a session is relative for a week, and then a date") {
    def ago(before: Long): String = SessionList.ago(now - before, now, zone)
    assertEquals(ago(0L), "now")
    assertEquals(ago(59_000L), "now")
    assertEquals(ago(minute), "1 min ago")
    assertEquals(ago(59 * minute), "59 min ago")
    assertEquals(ago(hour), "1 h ago")
    assertEquals(ago(23 * hour + 59 * minute), "23 h ago")
    assertEquals(ago(day), "1 day ago")
    assertEquals(ago(6 * day + 23 * hour), "6 days ago")
    assertEquals(ago(7 * day), "Nov 26")
    assertEquals(ago(400 * day), "2025-10-29")
    // A time after now, for example from another clock, is now.
    assertEquals(ago(-hour), "now")
  }

  test(
    "Session list: a folder under the home folder starts with ~, and a folder that ends with /. is the same folder"
  ) {
    assertEquals(SessionList.place(SessionList.folderKey("/fake/home"), home), "~")
    assertEquals(SessionList.place(SessionList.folderKey("/fake/home/GitHub/x"), home), "~/GitHub/x")
    assertEquals(SessionList.place(SessionList.folderKey("/fake/homework"), home), "/fake/homework")
    assertEquals(SessionList.folderKey("/a/b/."), SessionList.folderKey("/a/b"))
  }

  private def rows: Vector[CatalogRow] =
    Vector(
      row("s-new-0000", "/fake/home/x", now - 7 * minute, "how do you use llmQuery?"),
      row("s-none-000", "/fake/home/x", now - 2 * hour, ""),
      row("s-old-0000", "/fake/home/x/.", now - 9 * day, "tell me about this project"),
      row("s-ended-00", "/fake/home/x", now - 3 * hour, "list the files", SessionStatus.Ended(SessionOutcome.Parked)),
      row("s-other-00", "/tmp/y", now - hour, "ping"),
      row("s-other-01", "/tmp/z", now - day, "")
    )

  test("Session list: --list shows the sessions of the folder with a message, the newest first, one line for each") {
    val text = SessionList.text(listed(rows*), ListScope.Folder("/fake/home/x", "~/x"), Vector.empty, "dspy4s-harness")
    assertEquals(
      text,
      Vector(
        "Sessions in ~/x, the newest first:",
        "  s-new-0000  7 min ago  how do you use llmQuery?",
        "  s-ended-00  3 h ago    ended (parked) · list the files",
        "  s-old-0000  Nov 24     tell me about this project",
        "",
        "1 session with no message is not shown. 2 sessions are in 2 other folders.",
        "To see each session: dspy4s-harness --list --all",
        "To open a session: dspy4s-harness --session ID, or pick one with dspy4s-harness --resume"
      ).mkString("\n")
    )
  }

  test("Session list: --list --all shows each session in a group of its folder, and the newest folder first") {
    val failed = Vector("FAKE-bad.db" -> "FAKE-REASON")
    val text   = SessionList.text(listed(rows*), ListScope.All, failed, "dspy4s-harness")
    assertEquals(
      text,
      Vector(
        "6 sessions in 3 folders, the newest first:",
        "",
        "~/x (4)",
        "  s-new-0000  7 min ago  how do you use llmQuery?",
        "  s-none-000  2 h ago    (no message)",
        "  s-ended-00  3 h ago    ended (parked) · list the files",
        "  s-old-0000  Nov 24     tell me about this project",
        "",
        "/tmp/y (1)",
        "  s-other-00  1 h ago    ping",
        "",
        "/tmp/z (1)",
        "  s-other-01  1 day ago  (no message)",
        "",
        "Not listed: FAKE-bad.db: FAKE-REASON",
        "To open a session: dspy4s-harness --session ID, or pick one with dspy4s-harness --resume"
      ).mkString("\n")
    )
  }

  test("Session list: /sessions shows each session of the host in a group of its folder, and names /open and /reopen") {
    val text = SessionList.deskText(listed(rows*))
    assertEquals(
      text,
      Vector(
        "6 sessions in 3 folders, the newest first:",
        "",
        "~/x (4)",
        "  s-new-0000  7 min ago  how do you use llmQuery?",
        "  s-none-000  2 h ago    (no message)",
        "  s-ended-00  3 h ago    ended (parked) · list the files",
        "  s-old-0000  Nov 24     tell me about this project",
        "",
        "/tmp/y (1)",
        "  s-other-00  1 h ago    ping",
        "",
        "/tmp/z (1)",
        "  s-other-01  1 day ago  (no message)",
        "",
        "To show a session, type /open ID. A session that ended opens with /reopen ID."
      ).mkString("\n")
    )
    assertEquals(SessionList.deskText(Vector.empty), "The host has no session.")
  }

  test("Session list: a line gives the goal loop when it is on, and the files that the session made") {
    val loop = row("s-loop-000", "/x", now, "work", SessionStatus.Ended(SessionOutcome.Parked)).copy(
      loop = "met",
      ledger = Ledger(Vector.empty, Vector("/x/a", "/x/b"), 1, None, None, Vector.empty)
    )
    val text = SessionList.text(listed(loop), ListScope.Folder("/x", "/x"), Vector.empty, "dspy4s-harness")
    assert(text.linesIterator.contains("  s-loop-000  now  ended (parked) · goal loop met · work (2 files made)"), text)
    assertEquals(listed(row("s1", "/x", now, "m")).map(l => (l.loop, l.made)), Vector((None, 0)))
  }

  test("Session list: a home folder with no name gives no ~") {
    assertEquals(SessionList.place("/fake/home/x", Path.of("")), "/fake/home/x")
  }

  test("Session list: a folder with no session and a root with no session say so") {
    val none = SessionList.text(
      listed(rows*),
      ListScope.Folder("/fake/elsewhere", "/fake/elsewhere"),
      Vector.empty,
      "dspy4s-harness"
    )
    assert(none.startsWith("No session of the root is in /fake/elsewhere."), none)
    assert(none.contains("6 sessions are in 3 other folders."), none)
    val empty = SessionList.text(
      listed(row("s-none-000", "/fake/home/x", now, "")),
      ListScope.Folder("/fake/home/x", "~/x"),
      Vector.empty,
      "dspy4s-harness"
    )
    assert(empty.startsWith("No session in ~/x has a message."), empty)
    assertEquals(
      SessionList.text(Vector.empty, ListScope.All, Vector.empty, "dspy4s-harness"),
      "The root has no session."
    )
    val failed = Vector("b.db" -> "FAKE-REASON")
    val bad    = SessionList.text(Vector.empty, ListScope.Folder("/fake/home/x", "~/x"), failed, "dspy4s-harness")
    assert(bad.contains("1 journal does not open."), bad)
    assert(!bad.contains("FAKE-REASON"), bad)
  }

  test("Session list: a new line in an id, a folder or a message shows as an escape, so it adds no line") {
    val bad  = row("a\nFAKE-LINE", "/x\ny", now, "one\ntwo")
    val text = SessionList.text(listed(bad), ListScope.All, Vector.empty, "dspy4s-harness")
    assert(text.contains("\\u000a"), text)
    assertEquals(text.linesIterator.count(_.contains("FAKE-LINE")), 1, text)
    assert(!text.linesIterator.exists(_.startsWith("two")), text)
  }

  test("Session list: each status that is not idle shows before the message, and idle does not show") {
    val words = Vector(
      SessionStatus.InTurn                                  -> "in a turn",
      SessionStatus.Stopping                                -> "stopping",
      SessionStatus.Releasing                               -> "releasing",
      SessionStatus.Ended(SessionOutcome.Merged)            -> "ended (merged)",
      SessionStatus.Ended(SessionOutcome.Abandoned("FAKE")) -> "ended (abandoned)"
    )
    words.foreach { (status, word) =>
      assertEquals(listed(row("s1", "/x", now, "m", status)).map(_.status), Vector(Some(word)))
    }
    assertEquals(listed(row("s1", "/x", now, "m")).map(_.status), Vector(None))
  }
