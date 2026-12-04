package dspy4s.harness.cli

import dspy4s.harness.host.{CatalogRow, SessionStatus}
import dspy4s.harness.kernel.{Ledger, Owner, SessionId}
import munit.ScalaCheckSuite
import org.scalacheck.{Gen, Prop}

import java.nio.file.Path
import java.time.ZoneOffset
import java.util.Locale

/** The laws of the picker of `--resume` (the request of 2026-12-03): the keys move the selection in the shown sessions,
  * a text searches them, Ctrl+A switches between the folder and each folder, Enter opens the selected session and Esc
  * ends with none. The rows of the screen fit the width of the terminal.
  */
class PickerLaws extends ScalaCheckSuite:

  private val home   = Path.of("/fake/home")
  private val folder = "/fake/home/x"
  private val now    = 1_000_000_000_000L

  private val words = Vector("", "", "ping", "list the files", "how do you use llmQuery?", "Tell me ABOUT it", "café")

  /** The sessions of a root: two folders, and some sessions with no message. */
  private val listedGen: Gen[Vector[Listed]] = Gen.choose(0, 25).flatMap { n =>
    Gen.listOfN(n, Gen.zip(Gen.oneOf(folder, "/tmp/y"), Gen.oneOf(words), Gen.choose(0L, 1_000_000L))).map { parts =>
      val rows = parts.zipWithIndex.map { case ((f, message, before), i) =>
        CatalogRow(SessionId(f"s-$i%04d"), Owner.User, None, SessionStatus.Idle, 3L, f, now - before, message)
      }
      SessionList.of(rows.toVector, Vector.empty, home, now, ZoneOffset.UTC)
    }
  }

  private val keyGen: Gen[PickKey] = Gen.frequency(
    4 -> Gen.oneOf(PickKey.Up, PickKey.Down),
    1 -> Gen.oneOf(PickKey.PageUp, PickKey.PageDown, PickKey.Backspace, PickKey.Toggle, PickKey.Enter),
    2 -> Gen.oneOf("p", "i", "l", "T", " ", "é", "\u0007").map(PickKey.Typed(_))
  )

  /** The state after each key of `keys`, up to the first key that ends the picker, and how it ended. */
  private def walk(
      listed: Vector[Listed],
      keys  : List[PickKey],
      window: Int
  ): (Vector[Pick], Option[PickNext[SessionId]]) =
    keys.foldLeft((Vector(Picker.start(listed, folder)), Option.empty[PickNext[SessionId]])) {
      case ((states, Some(end)), _) => (states, Some(end))
      case ((states, None), key)    => Picker.step(states.last, key, listed, folder, window) match
          case PickNext.Stay(next) => (states :+ next, None)
          case end                 => (states, Some(end))
    }

  property("Picker: the selection stays in the shown sessions, and in the window of the screen") {
    Prop.forAll(listedGen, Gen.listOf(keyGen), Gen.choose(1, 6)) { (listed, keys, window) =>
      walk(listed, keys, window)._1.foreach { pick =>
        val n = Picker.shown(listed, folder, pick).size
        if n == 0 then assertEquals((pick.at, pick.top), (0, 0), pick.toString)
        else
          assert(pick.at >= 0 && pick.at < n, s"$pick of $n")
          assert(pick.top <= pick.at && pick.at < pick.top + window, s"$pick in a window of $window")
      }
    }
  }

  property(
    "Picker: Down selects the next session and Up the one before, a page key moves a window, and Down and Up move the window one row at most"
  ) {
    Prop.forAll(listedGen, Gen.listOf(keyGen), Gen.choose(1, 6)) { (listed, keys, window) =>
      walk(listed, keys, window)._1.foreach { pick =>
        val n                         = Picker.shown(listed, folder, pick).size
        def after(key: PickKey): Pick =
          Picker.step(pick, key, listed, folder, window) match
            case PickNext.Stay(next) => next
            case other               => fail(other.toString)
        val down = after(PickKey.Down)
        val up   = after(PickKey.Up)
        assertEquals(down.at, (pick.at + 1).min((n - 1).max(0)), pick.toString)
        assertEquals(up.at, (pick.at - 1).max(0), pick.toString)
        assert(Set(pick.top, pick.top + 1).contains(down.top), s"$pick to $down")
        assert(Set(pick.top, pick.top - 1).contains(up.top), s"$pick to $up")
        // A page key moves the selection by the rows of the window.
        assertEquals(after(PickKey.PageDown).at, (pick.at + window).min((n - 1).max(0)), pick.toString)
        assertEquals(after(PickKey.PageUp).at, (pick.at - window).max(0), pick.toString)
      }
    }
  }

  property("Picker: the shown sessions are the sessions of the scope that hold the search, in their order") {
    Prop.forAll(listedGen, Gen.listOf(keyGen)) { (listed, keys) =>
      walk(listed, keys, 4)._1.foreach { pick =>
        val scope = if pick.all then listed else listed.filter(l => l.folder == folder && l.message.nonEmpty)
        val query = pick.query.trim.toLowerCase(Locale.ROOT)
        assertEquals(Picker.shown(listed, folder, pick), scope.filter(_.searchText.contains(query)))
      }
    }
  }

  property("Picker: Enter opens the selected session, and Esc ends with none") {
    Prop.forAll(listedGen, Gen.listOf(keyGen)) { (listed, keys) =>
      walk(listed, keys, 4)._1.foreach { pick =>
        val shown = Picker.shown(listed, folder, pick)
        val enter = Picker.step(pick, PickKey.Enter, listed, folder, 4)
        assertEquals(enter, shown.lift(pick.at).fold(PickNext.Stay(pick))(l => PickNext.Open(l.id)))
        assertEquals(Picker.step(pick, PickKey.Escape, listed, folder, 4), PickNext.Cancel)
      }
    }
  }

  property(
    "Picker: a typed text goes at the end of the search, Backspace takes its last character, and both select the first session"
  ) {
    Prop.forAll(listedGen, Gen.listOf(keyGen)) { (listed, keys) =>
      walk(listed, keys, 4)._1.foreach { pick =>
        Picker.step(pick, PickKey.Typed("q"), listed, folder, 4) match
          case PickNext.Stay(next) => assertEquals(next, Pick(pick.query + "q", pick.all))
          case other               => fail(other.toString)
        Picker.step(pick, PickKey.Backspace, listed, folder, 4) match
          case PickNext.Stay(next) =>
            if pick.query.isEmpty then assertEquals(next, pick)
            else assertEquals(next, Pick(pick.query.dropRight(1), pick.all))
          case other => fail(other.toString)
        // A control character is not text, so it changes no search.
        assertEquals(Picker.step(pick, PickKey.Typed("\u0007"), listed, folder, 4), PickNext.Stay(pick))
      }
    }
  }

  property("Picker: Ctrl+A switches the scope, and keeps the selected session when the other scope shows it") {
    Prop.forAll(listedGen, Gen.listOf(keyGen)) { (listed, keys) =>
      walk(listed, keys, 4)._1.foreach { pick =>
        val before = Picker.shown(listed, folder, pick).lift(pick.at)
        Picker.step(pick, PickKey.Toggle, listed, folder, 4) match
          case PickNext.Stay(next) =>
            assertEquals(next.all, !pick.all)
            assertEquals(next.query, pick.query)
            val after = Picker.shown(listed, folder, next)
            before.filter(b => after.exists(_.id == b.id)).foreach(b => assertEquals(after(next.at).id, b.id))
          case other => fail(other.toString)
      }
    }
  }

  property("Picker: each row of the screen fits the width, the window is full, and the selected session has the mark") {
    Prop.forAll(listedGen, Gen.listOf(keyGen), Gen.choose(10, 120), Gen.choose(1, 6), Gen.choose(1, 6)) {
      (listed, keys, width, before, window) =>
        // The terminal can change its size, so the window of the walk is not always the window of the screen.
        walk(listed, keys, before)._1.foreach { pick =>
          val rows = Picker.rowsOf(listed, folder, "~/x", pick, width, window, Glyphs.unicode)
          rows.foreach(row => assert(MarkdownRows.columns(row.plain) < width, s"${row.plain} in $width columns"))
          val shown = Picker.shown(listed, folder, pick)
          assertEquals(rows.size, 3 + shown.size.min(window).max(1), rows.map(_.plain).mkString("\n"))
          if shown.nonEmpty then
            val marked = rows.filter(_.plain.startsWith(Glyphs.unicode.prompt))
            assertEquals(marked.size, 1, rows.map(_.plain).mkString("\n"))
        }
    }
  }

  test("Picker: it starts with the folder, or with each folder when the folder has no session with a message") {
    val rows = Vector(
      CatalogRow(SessionId("s1"), Owner.User, None, SessionStatus.Idle, 3L, folder, now, ""),
      CatalogRow(SessionId("s2"), Owner.User, None, SessionStatus.Idle, 3L, "/tmp/y", now, "ping")
    )
    val listed = SessionList.of(rows, Vector.empty, home, now, ZoneOffset.UTC)
    assertEquals(Picker.start(listed, folder), Pick(all = true))
    assertEquals(Picker.start(listed, "/tmp/y"), Pick())
  }

  test("Picker: the screen names the scope, the place of the selection, the search and the keys") {
    val rows = Vector(
      CatalogRow(SessionId("s-0001"), Owner.User, None, SessionStatus.Idle, 3L, folder, now - 120_000L, "ping"),
      CatalogRow(SessionId("s-0002"), Owner.User, None, SessionStatus.Idle, 3L, folder, now - 7_200_000L, "list it")
    )
    val listed = SessionList.of(rows, Vector.empty, home, now, ZoneOffset.UTC)
    val pick   = Pick(at = 1)
    val screen = Picker.rowsOf(listed, folder, "~/x", pick, 100, 5, Glyphs.unicode).map(_.plain)
    assertEquals(
      screen,
      Vector(
        "Open a session · ~/x · 2 of 2",
        "Search: ",
        "  s-0001  2 min ago  ping",
        "› s-0002  2 h ago    list it",
        "↑↓ move · Enter opens · type to search · Ctrl+A each folder · Esc ends"
      )
    )
    // A goal loop and the files that a session made show on its row.
    val loop = rows.head.copy(loop = "on 2/5", ledger = Ledger(Vector.empty, Vector("/a"), 1, None, None, Vector.empty))
    val more = SessionList.of(Vector(loop), Vector.empty, home, now, ZoneOffset.UTC)
    assertEquals(
      Picker.rowsOf(more, folder, "~/x", Pick(), 100, 5, Glyphs.unicode).map(_.plain).apply(2),
      "› s-0001  2 min ago  goal loop on 2/5 · ping (1 file made)"
    )
    // With each folder, a session also shows its folder.
    val each = Picker.rowsOf(listed, folder, "~/x", Pick(all = true), 100, 5, Glyphs.unicode).map(_.plain)
    assertEquals(each(2), "› s-0001  2 min ago  ping · ~/x")
    val all = Picker.rowsOf(listed, folder, "~/x", Pick(query = "zz", all = true), 100, 5, Glyphs.ascii).map(_.plain)
    assertEquals(
      all,
      Vector(
        "Open a session - each folder - none",
        "Search: zz",
        "No session matches the search.",
        "Up/Down move - Enter opens - type to search - Ctrl+A this folder - Esc ends"
      )
    )
  }
