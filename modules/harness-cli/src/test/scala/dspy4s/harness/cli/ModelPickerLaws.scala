package dspy4s.harness.cli

import dspy4s.harness.host.HostSupport.withRoot
import dspy4s.harness.host.ModelPair
import munit.ScalaCheckSuite
import org.jline.terminal.Attributes
import org.jline.terminal.impl.ExternalTerminal
import org.scalacheck.{Gen, Prop}

import java.io.{BufferedReader, ByteArrayInputStream, ByteArrayOutputStream, StringReader}
import java.nio.charset.StandardCharsets.UTF_8

/** The laws of the picker of `/model` in the rich console (docs/code-harness/PROVIDERS.md, 6.1), and of the terminal
  * that the line editor lends to it (`ClientConsole.onTerminal`).
  */
class ModelPickerLaws extends ScalaCheckSuite:

  private val items = Vector(
    ModelItem(ModelPair("a", "m1"), "window 64,000 tokens, levels low high", current = true),
    ModelItem(ModelPair("b", "m4"), "levels high", current = false),
    ModelItem(ModelPair("b", "m5"), "", current = false)
  )

  private def terminalOf(keys: String, screen: ByteArrayOutputStream = ByteArrayOutputStream()): ExternalTerminal =
    ExternalTerminal("fake", "xterm-256color", ByteArrayInputStream(keys.getBytes(UTF_8)), screen, UTF_8)

  /** The states and the end of `keys` from the start, for a window of `window` rows. */
  private def walk(keys: List[PickKey], window: Int): (Vector[Pick], Option[PickNext[ModelPair]]) =
    keys.foldLeft((Vector(ModelPicker.start(items, window)), Option.empty[PickNext[ModelPair]])) {
      case ((states, None), key) => ModelPicker.step(states.last, key, items, window) match
          case PickNext.Stay(next) => (states :+ next, None)
          case end                 => (states, Some(end))
      case (done, _) => done
    }

  private val keyGen: Gen[PickKey] = Gen.oneOf(
    Gen.oneOf(PickKey.Up, PickKey.Down, PickKey.PageUp, PickKey.PageDown, PickKey.Backspace, PickKey.Toggle),
    Gen.oneOf("a", "b", "m", "4", "/", "z").map(PickKey.Typed(_))
  )

  test("ModelPicker: it starts on the model of the session, and the search keeps each model whose full name holds it") {
    assertEquals(ModelPicker.start(items, 5), Pick())
    assertEquals(ModelPicker.start(items.map(i => i.copy(current = i.pair.model == "m5")), 2), Pick(at = 2, top = 1))
    assertEquals(ModelPicker.start(items.map(_.copy(current = false)), 5), Pick())
    assertEquals(ModelPicker.shown(items, Pick(query = " B/")), items.drop(1))
    assertEquals(ModelPicker.shown(items, Pick(query = "m5")), Vector(items(2)))
    assertEquals(ModelPicker.shown(items, Pick(query = "zz")), Vector.empty)
  }

  test("ModelPicker: Down and Enter give the next model, a search selects its first model, and Esc gives none") {
    assertEquals(walk(List(PickKey.Down, PickKey.Enter), 5)._2, Some(PickNext.Open(ModelPair("b", "m4"))))
    assertEquals(walk(List(PickKey.Up, PickKey.Enter), 5)._2, Some(PickNext.Open(ModelPair("a", "m1"))))
    assertEquals(walk(List(PickKey.Typed("m5"), PickKey.Enter), 5)._2, Some(PickNext.Open(ModelPair("b", "m5"))))
    assertEquals(walk(List(PickKey.Down, PickKey.Escape), 5)._2, Some(PickNext.Cancel))
    // Enter with no model that matches the search does nothing, and Ctrl+A changes nothing.
    assertEquals(walk(List(PickKey.Typed("zz"), PickKey.Enter), 5), (Vector(Pick(), Pick("zz"), Pick("zz")), None))
    assertEquals(walk(List(PickKey.Toggle), 5), (Vector(Pick(), Pick()), None))
  }

  property("ModelPicker: after each key the selection is a shown model in the window, and Enter gives that model") {
    Prop.forAll(Gen.listOf(keyGen), Gen.choose(1, 4)) { (keys, window) =>
      walk(keys, window)._1.foreach { pick =>
        val shown = ModelPicker.shown(items, pick)
        assert(pick.at >= 0 && (shown.isEmpty || pick.at < shown.size), pick.toString)
        assert(pick.top <= pick.at && pick.at < pick.top + window || shown.isEmpty, pick.toString)
        assertEquals(
          ModelPicker.step(pick, PickKey.Enter, items, window),
          shown.lift(pick.at).fold[PickNext[ModelPair]](PickNext.Stay(pick))(item => PickNext.Open(item.pair))
        )
      }
    }
  }

  test(
    "ModelPicker: the screen names the place of the selection, the search, the facts, the model of the session and the keys"
  ) {
    assertEquals(
      ModelPicker.rowsOf(items, Pick(), 100, 5, Glyphs.unicode).map(_.plain),
      Vector(
        "Pick the model of the session · 1 of 3",
        "Search: ",
        "› a/m1  window 64,000 tokens, levels low high · this session",
        "  b/m4  levels high",
        "  b/m5",
        "↑↓ move · Enter picks · type to search · Esc ends"
      )
    )
    assertEquals(
      ModelPicker.rowsOf(items, Pick(query = "zz"), 100, 5, Glyphs.ascii).map(_.plain),
      Vector(
        "Pick the model of the session - none",
        "Search: zz",
        "No enabled model matches the search.",
        "Up/Down move - Enter picks - type to search - Esc ends"
      )
    )
    // The window shows only its rows, and no row reaches the last column.
    val narrow = ModelPicker.rowsOf(items, Pick(at = 2, top = 1), 30, 2, Glyphs.unicode).map(_.plain)
    assertEquals(narrow.size, 5)
    assert(narrow(2).startsWith("  b/m4") && narrow(3).startsWith("› b/m5"), narrow.mkString("\n"))
    narrow.foreach(row => assert(MarkdownRows.columns(row) < 30, row))
  }

  test("ModelPicker: on a terminal, Down and Enter pick the second model, and the terminal gets its modes back") {
    val terminal = terminalOf("\u001b[B\r")
    val before   = terminal.getAttributes
    try
      assertEquals(ModelPicker.run(terminal, false, items), Some(ModelPair("b", "m4")))
      val after = terminal.getAttributes
      Vector(Attributes.LocalFlag.ISIG, Attributes.LocalFlag.ICANON, Attributes.LocalFlag.ECHO).foreach(flag =>
        assertEquals(after.getLocalFlag(flag), before.getLocalFlag(flag), flag.toString)
      )
    finally terminal.close()
    // Ctrl-C and the end of the input give no model.
    Vector("\u0003", "").foreach { keys =>
      val other = terminalOf(keys)
      try assertEquals(ModelPicker.run(other, false, items), None, keys)
      finally other.close()
    }
  }

  test(
    "ModelPicker: the line editor lends its terminal to a picker, and prints each text of the picker time after it"
  ) {
    withRoot { root =>
      val screen  = ByteArrayOutputStream()
      val console = EditorConsole.on(terminalOf("\u001b[B\r", screen), root.resolve("history"), identity)
      try
        val picked = console.onTerminal { (terminal, color) =>
          console.print("FAKE-HELD-TEXT")
          assert(!screen.toString(UTF_8).contains("FAKE-HELD-TEXT"))
          ModelPicker.run(terminal, color, items)
        }
        assertEquals(picked, Some(Some(ModelPair("b", "m4"))))
        val shown = screen.toString(UTF_8)
        assert(shown.contains("Pick the model of the session") && shown.contains("FAKE-HELD-TEXT"), shown)
        assert(shown.indexOf("FAKE-HELD-TEXT") > shown.indexOf("Pick the model of the session"), shown)
      finally console.close()
    }
    val plain = PlainConsole(BufferedReader(StringReader("")), java.io.PrintStream(ByteArrayOutputStream()))
    assertEquals(plain.onTerminal((_, _) => fail("the plain console has no terminal")), None)
  }
