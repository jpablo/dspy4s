package dspy4s.harness.cli

import dspy4s.harness.host.HostSupport.withRoot
import org.jline.terminal.{Attributes, Size, Terminal}
import org.jline.terminal.impl.{DumbTerminal, ExternalTerminal}
import org.jline.utils.{Curses, InfoCmp, ScreenTerminal}

import java.io.{BufferedReader, ByteArrayInputStream, ByteArrayOutputStream, PipedInputStream, PipedOutputStream}
import java.io.{InputStream, OutputStream, PrintStream, StringReader}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.jdk.CollectionConverters.*

/** The laws of the consoles of the terminal client (CODE_HARNESS_DESIGN.md, 10.6): the plain console of a script, and
  * the line editor of a person.
  *
  * The editor runs on a `DumbTerminal` or an `ExternalTerminal` of streams, so the laws need no real terminal. A
  * terminal of `TerminalBuilder` with streams uses a pseudo-terminal of the system. That terminal drops its input at
  * Ctrl-C and at the end of the stream, so its results depend on the machine. Only the `ExternalTerminal` binds the key
  * of a paste and writes the modes of the terminal.
  */
class ConsoleLaws extends munit.FunSuite:

  private def terminal(in: InputStream, out: OutputStream = ByteArrayOutputStream()): Terminal =
    DumbTerminal("fake", Terminal.TYPE_DUMB, in, out, UTF_8)

  private def terminal(input: String): Terminal = terminal(ByteArrayInputStream(input.getBytes(UTF_8)))

  private def external(in: InputStream, out: OutputStream): Terminal =
    ExternalTerminal("fake", "xterm-256color", in, out, UTF_8)

  private def withHistory[A](body: Path => A): A = withRoot(root => body(root.resolve("history")))

  /** True when `condition` holds within 10 seconds. */
  private def soon(condition: => Boolean): Boolean =
    val end = System.nanoTime() + 10_000_000_000L
    while !condition && System.nanoTime() < end do Thread.sleep(20)
    condition

  test("CLI: the plain console gives each line, then End") {
    val console = PlainConsole(BufferedReader(StringReader("one\n/two\n")), PrintStream(ByteArrayOutputStream()))
    assertEquals(Vector.fill(3)(console.read()), Vector(Typed.Text("one"), Typed.Text("/two"), Typed.End))
  }

  test("CLI editor: a line that ends with one \\ goes on, and the message has a new line in its place") {
    withHistory { history =>
      val console = EditorConsole.on(terminal("first line\\\nsecond line\nkeep \\\\\nthird\n"), history, identity)
      try
        assertEquals(console.read(), Typed.Text("first line\nsecond line"))
        assertEquals(console.read(), Typed.Text("keep \\\\"))
        assertEquals(console.read(), Typed.Text("third"))
        assertEquals(console.read(), Typed.End)
      finally console.close()
    }
  }

  test("CLI editor: a paste keeps each \\ at the end of its lines") {
    withHistory { history =>
      val paste   = "\u001b[200~docker run \\\n  --rm alpine echo hi\u001b[201~\n"
      val console = EditorConsole.on(
        external(ByteArrayInputStream(paste.getBytes(UTF_8)), ByteArrayOutputStream()),
        history,
        identity
      )
      try assertEquals(console.read(), Typed.Text("docker run \\\n  --rm alpine echo hi"))
      finally console.close()
    }
  }

  test("CLI editor: a message keeps each ! and each \\ that is not at the end of a line") {
    withHistory { history =>
      val console = EditorConsole.on(terminal("fix it!! now, with \\d+ and !0\n"), history, identity)
      try assertEquals(console.read(), Typed.Text("fix it!! now, with \\d+ and !0"))
      finally console.close()
    }
  }

  test("CLI editor: the history file keeps each line, with the mask of the secrets") {
    withHistory { history =>
      val mask    = (text: String) => text.replace("FAKE-SECRET-VALUE", "***")
      val console = EditorConsole.on(terminal("hello FAKE-SECRET-VALUE\n/status\n"), history, mask)
      try assertEquals(Vector.fill(3)(console.read()).last, Typed.End)
      finally console.close()
      val text = Files.readString(history)
      assert(text.contains("hello ***") && text.contains("/status"), text)
      assert(!text.contains("FAKE-SECRET-VALUE"), text)
    }
  }

  // A dumb terminal makes JLine start a thread that draws the prompt again over the echo of the key. An xterm terminal
  // draws each character as '*', as the terminal of a person does.
  test("CLI editor: a masked line gives the text, and neither the screen nor the history file shows it") {
    withHistory { history =>
      val input   = ByteArrayInputStream("/providers key fake\nFAKE-KEY-OF-THE-LAW\n/status\n".getBytes(UTF_8))
      val screen  = ByteArrayOutputStream()
      val console = EditorConsole.on(external(input, screen), history, identity)
      try
        assertEquals(console.read(), Typed.Text("/providers key fake"))
        assertEquals(console.secret("The key of fake: "), Some("FAKE-KEY-OF-THE-LAW"))
        // The end of the masked read keeps its prompt, and draws no prompt mark, so the screen still tells what the
        // stars are.
        val drawn = screen.toString(UTF_8)
        val read  = drawn.substring(drawn.indexOf("The key of fake: "))
        assert(!read.contains("› "), read.replace("\u001b", "ESC"))
        assertEquals(console.read(), Typed.Text("/status"))
        assertEquals(console.secret("The key of fake: "), None)
      finally console.close()
      val text = Files.readString(history)
      assert(text.contains("/providers key fake") && text.contains("/status"), text)
      assert(!text.contains("FAKE-KEY-OF-THE-LAW"), text)
      // The terminal of streams reads all of its input at once, before the first read, and echoes it. So the law reads
      // the screen from the prompt of the key on.
      val shown = screen.toString(UTF_8)
      val from  = shown.indexOf("The key of fake: ")
      assert(from >= 0 && !shown.substring(from).contains("FAKE-KEY-OF-THE-LAW"), shown)
      assert(shown.substring(from).count(_ == '*') >= "FAKE-KEY-OF-THE-LAW".length, shown)
    }
  }

  test("CLI: the plain console has no masked line") {
    val console = PlainConsole(BufferedReader(StringReader("FAKE-KEY\n")), PrintStream(ByteArrayOutputStream()))
    assertEquals(console.secret("The key: "), None)
    assertEquals(console.read(), Typed.Text("FAKE-KEY"))
  }

  test("CLI editor: Ctrl-C on an empty line gives Interrupt, and the editor reads the next line after it") {
    withHistory { history =>
      val writer  = PipedOutputStream()
      val term    = terminal(PipedInputStream(writer, 4096))
      val console = EditorConsole.on(term, history, identity)
      val got     = AtomicReference[Typed]()
      val reader  = Thread.ofPlatform().daemon(true).start(() => got.set(console.read()))
      // The signal reaches the editor only while it waits for a line, so the law raises it until the read ends.
      val deadline = System.nanoTime() + 10_000_000_000L
      while reader.isAlive && System.nanoTime() < deadline do
        term.raise(Terminal.Signal.INT)
        reader.join(50)
      try
        assertEquals(got.get, Typed.Interrupt)
        writer.write("next\n".getBytes(UTF_8))
        writer.flush()
        assertEquals(console.read(), Typed.Text("next"))
      finally
        writer.close()
        console.close()
    }
  }

  test("CLI editor: the editor turns off the signals of the terminal, so Ctrl-C is a key and never a signal to jobs") {
    withHistory { history =>
      val writer  = PipedOutputStream()
      val term    = external(PipedInputStream(writer, 4096), ByteArrayOutputStream())
      val console = EditorConsole.on(term, history, identity)
      try assert(!term.getAttributes.getLocalFlag(Attributes.LocalFlag.ISIG), term.getAttributes.toString)
      finally
        writer.close()
        console.close()
    }
  }

  test("CLI editor: the Ctrl-C key on a line with text clears the text, and on an empty line gives Interrupt") {
    withHistory { history =>
      val writer  = PipedOutputStream()
      val term    = external(PipedInputStream(writer, 4096), ByteArrayOutputStream())
      val console = EditorConsole.on(term, history, identity)
      try
        // The key comes before the reads, as a Ctrl-C while no read waits: the next read gets it.
        writer.write("FAKE-HALF\u0003next\n\u0003".getBytes(UTF_8))
        writer.flush()
        assertEquals(console.read(), Typed.Text("next"))
        assertEquals(console.read(), Typed.Interrupt)
      finally
        writer.close()
        console.close()
    }
  }

  test("CLI editor: Ctrl-C outside a read runs the action of the client, and after close it runs nothing") {
    withHistory { history =>
      val term    = terminal(PipedInputStream(PipedOutputStream(), 4096))
      val console = EditorConsole.on(term, history, identity)
      val calls   = CountDownLatch(2)
      console.onInterrupt(() => calls.countDown())
      term.raise(Terminal.Signal.INT)
      assertEquals(calls.getCount, 1L)
      console.close()
      term.raise(Terminal.Signal.INT)
      assertEquals(calls.getCount, 1L)
    }
  }

  test("CLI editor: close during a read ends the read, and the terminal gets bracketed paste off again") {
    withHistory { history =>
      val writer  = PipedOutputStream()
      val out     = ByteArrayOutputStream()
      val console = EditorConsole.on(external(PipedInputStream(writer, 4096), out), history, identity)
      val got     = AtomicReference[Typed]()
      val reader  = Thread.ofPlatform().daemon(true).start(() => got.set(console.read()))
      try
        // The read has started when the editor turns bracketed paste on.
        assert(soon(out.toString(UTF_8).contains("\u001b[?2004h")), out.toString(UTF_8))
        val start = System.nanoTime()
        console.close()
        assert(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 5, "close waited too long")
        reader.join(5_000)
        assert(!reader.isAlive, "the read did not end at close")
        assertEquals(got.get, Typed.End)
        val text = out.toString(UTF_8)
        assert(text.lastIndexOf("\u001b[?2004l") > text.lastIndexOf("\u001b[?2004h"), text)
        assertEquals(console.read(), Typed.End)
        console.close()
      finally writer.close()
    }
  }

  // ── The screen of CLI_SCREEN.md ──

  /** An `ExternalTerminal` of 80 columns and 24 rows. `terminalOf` gives it back by its output. */
  private def sized(writer: PipedOutputStream, out: ByteArrayOutputStream): Terminal =
    val terminal = external(PipedInputStream(writer, 4096), out)
    terminal.setSize(Size.of(80, 24))
    ConsoleLaws.terminals.put(out, terminal): Unit
    terminal

  /** The terminal of `sized` whose output is `out`. */
  private def terminalOf(out: ByteArrayOutputStream): Option[Terminal] = Option(ConsoleLaws.terminals.get(out))

  /** A live block of a turn with `rows`. */
  private def busy(rows: String*): Live = Live(rows.toVector.map(Row.of(_)), busy = true, title = "● dspy4s · shop")

  /** What a person sees after the output `out`. */
  private def seen(out: ByteArrayOutputStream): Vector[String] = FakeScreen.of(out.toString(UTF_8), 80, 24)

  private def shadedRow(out: ByteArrayOutputStream, prefix: String): Boolean =
    val screen = ScreenTerminal(80, 24)
    screen.write(out.toString(UTF_8)): Unit
    val cells = Array.ofDim[Long](80 * 24)
    screen.dump(cells, null)
    cells.grouped(80).exists { row =>
      val text  = row.map(cell => ScreenTerminal.cellCodePoint(cell).toChar).mkString
      val shade = ScreenTerminal.cellBackground(row.head)
      text.startsWith(prefix) && row.forall(cell =>
        ScreenTerminal.cellHasBackground(cell) && ScreenTerminal.cellBackground(cell) == shade
      )
    }

  /** Runs `body` with an editor on a terminal of 80 columns, with the live block `live`, while a read waits. The
    * terminal shows `before` first, so a law can put the prompt at the bottom of the window.
    */
  private def editing(live: AtomicReference[Live], footer: () => Option[Row] = () => None, before: String = "")(
      body: (EditorConsole, PipedOutputStream, ByteArrayOutputStream, AtomicReference[Typed]) => Unit
  ): Unit =
    withHistory { history =>
      val writer = PipedOutputStream()
      val out    = ByteArrayOutputStream()
      out.write(before.getBytes(UTF_8))
      val console = EditorConsole.on(sized(writer, out), history, identity)
      val got     = AtomicReference[Typed]()
      console.watch(() => live.get, _ => footer())
      val reader = Thread.ofPlatform().daemon(true).start(() => got.set(console.read()))
      try body(console, writer, out, got)
      finally
        console.close()
        writer.close()
        reader.join(5_000)
    }

  test("CLI editor: the live block shows above the rule and the prompt, and a smaller block leaves no old row") {
    val live = AtomicReference(busy("  FAKE-ROW-A", "  FAKE-ROW-B", "  FAKE-ROW-C"))
    editing(live) { (_, _, out, _) =>
      assert(soon(seen(out).exists(_.contains("FAKE-ROW-C"))), seen(out).mkString("\n"))
      val shown = seen(out)
      val first = shown.indexWhere(_.contains("FAKE-ROW-A"))
      assertEquals(
        shown.slice(first, first + 6).map(_.take(14)),
        Vector("  FAKE-ROW-A", "  FAKE-ROW-B", "  FAKE-ROW-C", "─" * 14, "", "›")
      )
      live.set(busy("  FAKE-ROW-Z"))
      def old(rows: Vector[String]) = rows.exists(r => r.contains("FAKE-ROW-A") || r.contains("FAKE-ROW-B"))
      assert(soon(seen(out).exists(_.contains("FAKE-ROW-Z")) && !old(seen(out))), seen(out).mkString("\n"))
    }
  }

  test("CLI editor: a live block taller than the window shows its last rows, above one rule and the prompt") {
    // A draft in the view `full`, or a cell in full detail, can be taller than the window (CLI_SCREEN.md, 13).
    def block(tick: Int) = busy(((1 to 40).map(i => f"  FAKE-ROW-$i%02d") :+ s"  FAKE-TICK-$tick")*)
    val live             = AtomicReference(block(0))
    editing(live, () => Some(Row.of("  FAKE-FOOTER"))) { (_, _, out, _) =>
      assert(soon(seen(out).exists(_.contains("FAKE-TICK-0"))), seen(out).mkString("\n"))
      // The status line changes at each tick, as its spinner does, so the console draws the block again each time.
      (1 to 8).foreach { tick =>
        live.set(block(tick))
        Thread.sleep(130)
      }
      assert(soon(seen(out).exists(_.contains("FAKE-TICK-8"))), seen(out).mkString("\n"))
      Thread.sleep(300)
      val shown = seen(out)
      // No copy of the block goes into the scrollback of the terminal.
      val back = FakeScreen.scrollbackOf(out.toString(UTF_8), 80, 24)
      assert(!back.exists(_.contains("FAKE-")), back.mkString("\n"))
      val rule = shown.indexWhere(_.startsWith("─"))
      assertEquals(shown.count(_.startsWith("─")), 1, shown.mkString("\n"))
      assert(rule > 0 && shown(rule - 1) == "  FAKE-TICK-8", shown.mkString("\n"))
      assertEquals(shown.lift(rule + 1), Some(""), shown.mkString("\n"))
      assert(shown.lift(rule + 2).exists(_.startsWith("›")), shown.mkString("\n"))
      assertEquals(shown.last, "  FAKE-FOOTER", shown.mkString("\n"))
      // The rows above the rule are the last rows of the block, in their order, with no row twice.
      val rows = shown.take(rule - 1).filter(_.contains("FAKE-ROW"))
      assert(rows.nonEmpty, shown.mkString("\n"))
      assertEquals(rows, (41 - rows.size to 40).map(i => f"  FAKE-ROW-$i%02d").toVector, shown.mkString("\n"))
    }
  }

  test("CLI editor: Enter keeps a blank line and the line of the person in the history") {
    val live = AtomicReference(busy("  FAKE-ROW-A", "  FAKE-ROW-B"))
    editing(live) { (console, writer, out, got) =>
      assert(soon(seen(out).exists(_.contains("FAKE-ROW-B"))), seen(out).mkString("\n"))
      console.print("Previous output")
      writer.write("hi\r".getBytes(UTF_8))
      writer.flush()
      assert(soon(got.get == Typed.Text("hi")), String.valueOf(got.get))
      val shown = seen(out)
      assert(shown.sliding(3).contains(Vector("Previous output", "", "› hi")), shown.mkString("\n"))
      assert(!shown.exists(_.contains("FAKE-ROW")), shown.mkString("\n"))
    }
  }

  test("CLI editor: the background fills each row of a long paste") {
    val live    = AtomicReference(busy("  FAKE-ROW-A"))
    val message = "First line\nSecond line " + "x" * 1_050
    editing(live) { (_, writer, out, got) =>
      assert(soon(shadedRow(out, "› ")), seen(out).mkString("\n"))
      writer.write(s"\u001b[200~${message}\u001b[201~".getBytes(UTF_8))
      writer.flush()

      assert(
        soon(shadedRow(out, "› First line") && shadedRow(out, "  Second line") &&
          shadedRow(out, "x" * 24 + " ")),
        seen(out).mkString("\n")
      )
      writer.write('\r')
      writer.flush()
      assert(soon(got.get == Typed.Text(message)), String.valueOf(got.get))
    }
  }

  test("CLI editor: the background fills each row of a saved message") {
    val live = AtomicReference(busy("  FAKE-ROW-A"))
    editing(live) { (console, _, out, _) =>
      assert(soon(seen(out).contains("›")), seen(out).mkString("\n"))
      console.printRows(Screen.typed("First saved line\nSecond saved line", Glyphs.unicode))
      assert(
        soon(shadedRow(out, "› First saved line") && shadedRow(out, "  Second saved line")),
        seen(out).mkString("\n")
      )
    }
  }

  test("CLI editor: the tint is close to the reported color on dark and light terminals") {
    assertEquals(EditorConsole.tintBackground(0x10151b), 0x1c2126)
    assertEquals(EditorConsole.tintBackground(0xf6f4f0), 0xeae8e4)
  }

  // In a live run of 2026-11-16, Ctrl-C during a turn left a frozen copy of the live block, its status line and its
  // rule on the screen, above the result of the stop. /stop, which Enter sends, left no copy.
  test("CLI editor: Ctrl-C on an empty line keeps no live block in the history, as Enter does") {
    val live = AtomicReference(busy("  FAKE-ROW-A", "  FAKE-ROW-B"))
    editing(live) { (_, writer, out, got) =>
      assert(soon(seen(out).exists(_.contains("FAKE-ROW-B"))), seen(out).mkString("\n"))
      writer.write("\u0003".getBytes(UTF_8))
      writer.flush()
      assert(soon(got.get == Typed.Interrupt), String.valueOf(got.get))
      val shown = seen(out)
      assert(!shown.exists(_.contains("FAKE-ROW")), shown.mkString("\n"))
    }
  }

  test("CLI editor: Ctrl-O runs the action of the client during a read") {
    val live   = AtomicReference(busy("  FAKE-ROW-A"))
    val counts = java.util.concurrent.atomic.AtomicInteger(0)
    editing(live) { (console, writer, out, _) =>
      console.onDetail(() => counts.incrementAndGet(): Unit)
      assert(soon(seen(out).exists(_.contains("FAKE-ROW-A"))), seen(out).mkString("\n"))
      writer.write("\u000f".getBytes(UTF_8))
      writer.flush()
      assert(soon(counts.get == 1), counts.get.toString)
    }
  }

  test("CLI editor: during a turn the cursor is a blinking block with the title of the turn, and close gives it back") {
    val live = AtomicReference(busy("  FAKE-ROW-A"))
    editing(live) { (console, _, out, _) =>
      assert(soon(out.toString(UTF_8).contains("\u001b[1 q")), out.toString(UTF_8))
      assert(soon(out.toString(UTF_8).contains("\u001b]0;● dspy4s · shop\u0007")), out.toString(UTF_8))
      val mark = out.toString(UTF_8).length
      live.set(Live(Vector.empty, busy = false, title = "dspy4s · shop"))
      assert(soon(out.toString(UTF_8).drop(mark).contains("\u001b[0 q")), out.toString(UTF_8).drop(mark))
      assert(soon(!seen(out).exists(_.contains("FAKE-ROW-A"))), seen(out).mkString("\n"))
      live.set(busy("  FAKE-ROW-B"))
      assert(soon(seen(out).exists(_.contains("FAKE-ROW-B"))), seen(out).mkString("\n"))
      console.close()
      val text = out.toString(UTF_8)
      assert(text.lastIndexOf("\u001b[0 q") > text.lastIndexOf("\u001b[1 q"), text)
    }
  }

  test("CLI editor: a row with a % shows it as it is, and the footer shows its row") {
    val live = AtomicReference(busy("  $ date +%s"))
    editing(live, () => Some(Row.of("  FAKE-FOOTER"))) { (_, _, out, _) =>
      assert(soon(seen(out).exists(_.contains("$ date +%s"))), seen(out).mkString("\n"))
      assert(soon(out.toString(UTF_8).contains("FAKE-FOOTER")), out.toString(UTF_8))
    }
  }

  test("CLI editor: a key at the bottom of the window keeps one rule and a blank line above the prompt") {
    // A live session of 2026-11-11: the first key after the footer showed a second rule and an empty row above the
    // prompt, at the bottom of the window.
    val live   = AtomicReference(Live(Vector.empty, busy = false, title = "dspy4s · shop"))
    val before = (1 to 23).map(i => s"FAKE-LINE-$i").mkString("", "\r\n", "\r\n")
    editing(live, () => Some(Row.of("  FAKE-FOOTER")), before) { (_, writer, out, _) =>
      assert(soon(seen(out).exists(_.contains("FAKE-FOOTER"))), seen(out).mkString("\n"))
      writer.write("H".getBytes(UTF_8))
      writer.flush()
      assert(soon(seen(out).exists(_.startsWith("› H"))), seen(out).mkString("\n"))
      // A few ticks of the timer, so each redraw after the key is on the screen.
      Thread.sleep(400)
      val shown = seen(out)
      assertEquals(shown.count(_.startsWith("─")), 1, shown.mkString("\n"))
      val prompt = shown.indexWhere(_.startsWith("› H"))
      assertEquals(prompt - shown.indexWhere(_.startsWith("─")), 2, shown.mkString("\n"))
      assertEquals(shown(prompt - 1), "", shown.mkString("\n"))
      assertEquals(shown.last, "  FAKE-FOOTER", shown.mkString("\n"))
    }
  }

  test("CLI editor: a resize of the window keeps the live block, rule and blank line above the prompt") {
    // JLine redraws the whole prompt at a resize, from the row of the cursor, which is the last row of the prompt. The
    // terminal loses one column and keeps its rows, so the model of the screen, which has no resize, stays right.
    val live = AtomicReference(busy("  FAKE-ROW-A"))
    editing(live, () => Some(Row.of("  FAKE-FOOTER"))) { (console, writer, out, _) =>
      val _ = console
      assert(soon(seen(out).exists(_.contains("FAKE-FOOTER"))), seen(out).mkString("\n"))
      writer.write("H".getBytes(UTF_8))
      writer.flush()
      assert(soon(seen(out).exists(_.startsWith("› H"))), seen(out).mkString("\n"))
      Thread.sleep(300)
      val mark = out.size
      terminalOf(out).foreach { terminal =>
        terminal.setSize(Size.of(79, 24))
        terminal.raise(Terminal.Signal.WINCH)
      }
      assert(soon(out.size > mark), "the resize drew nothing")
      Thread.sleep(400)
      val shown = seen(out)
      assertEquals(shown.count(_.contains("FAKE-ROW-A")), 1, shown.mkString("\n"))
      assertEquals(shown.count(_.startsWith("─")), 1, shown.mkString("\n"))
      val prompt = shown.indexWhere(_.startsWith("› H"))
      assertEquals(prompt - shown.indexWhere(_.startsWith("─")), 2, shown.mkString("\n"))
      assertEquals(shown(prompt - 1), "", shown.mkString("\n"))
      assertEquals(shown(prompt), "› H", shown.mkString("\n"))
    }
  }

  test("CLI editor: a resize at the bottom of the window keeps a live block of three rows once, above one rule") {
    // The prompt has six rows, and the cursor is on the last of them, right above the footer. At a smaller width, the
    // status also clears the row above the footer, which is the row of the prompt mark.
    val live   = AtomicReference(busy("  FAKE-ROW-A", "  FAKE-ROW-B", "  FAKE-ROW-C"))
    val before = (1 to 23).map(i => s"FAKE-LINE-$i").mkString("", "\r\n", "\r\n")
    editing(live, () => Some(Row.of("  FAKE-FOOTER")), before) { (_, writer, out, _) =>
      assert(soon(seen(out).exists(_.contains("FAKE-FOOTER"))), seen(out).mkString("\n"))
      writer.write("H".getBytes(UTF_8))
      writer.flush()
      assert(soon(seen(out).exists(_.startsWith("› H"))), seen(out).mkString("\n"))
      Thread.sleep(300)
      val mark = out.size
      terminalOf(out).foreach { terminal =>
        terminal.setSize(Size.of(79, 24))
        terminal.raise(Terminal.Signal.WINCH)
      }
      assert(soon(out.size > mark), "the resize drew nothing")
      Thread.sleep(400)
      val shown = seen(out)
      Vector("FAKE-ROW-A", "FAKE-ROW-B", "FAKE-ROW-C").foreach(row =>
        assertEquals(shown.count(_.contains(row)), 1, shown.mkString("\n"))
      )
      // The resize keeps the session row above the live block and the blank row below the rule.
      assertEquals(
        shown.takeRight(8).map(_.take(14)),
        Vector("FAKE-LINE-23", "  FAKE-ROW-A", "  FAKE-ROW-B", "  FAKE-ROW-C", "─" * 14, "", "› H", "  FAKE-FOOTER"),
        shown.mkString("\n")
      )
      assertEquals(shown.count(_.startsWith("─")), 1, shown.mkString("\n"))
    }
  }

  test("CLI editor: close removes the footer from the last row") {
    val live = AtomicReference(Live(Vector.empty, busy = false, title = "dspy4s · shop"))
    editing(live, () => Some(Row.of("  FAKE-FOOTER"))) { (console, _, out, _) =>
      assert(soon(seen(out).exists(_.contains("FAKE-FOOTER"))), seen(out).mkString("\n"))
      console.close()
      assert(!seen(out).exists(_.contains("FAKE-FOOTER")), seen(out).mkString("\n"))
    }
  }

  test("CLI editor: a footer that first shows during a turn keeps the live block, rule and blank line") {
    val live   = AtomicReference(busy("  FAKE-ROW-A", "  FAKE-ROW-B"))
    val footer = AtomicReference(Option.empty[Row])
    val before = (1 to 23).map(i => s"FAKE-LINE-$i").mkString("", "\r\n", "\r\n")
    editing(live, () => footer.get, before) { (_, writer, out, _) =>
      assert(soon(seen(out).exists(_.contains("FAKE-ROW-B"))), seen(out).mkString("\n"))
      footer.set(Some(Row.of("  FAKE-FOOTER")))
      assert(soon(seen(out).exists(_.contains("FAKE-FOOTER"))), seen(out).mkString("\n"))
      writer.write("H".getBytes(UTF_8))
      writer.flush()
      assert(soon(seen(out).exists(_.startsWith("› H"))), seen(out).mkString("\n"))
      Thread.sleep(400)
      val shown = seen(out)
      val mark  = shown.indexWhere(_.startsWith("› H"))
      assertEquals(
        shown.slice(mark - 4, mark + 2).map(_.take(14)),
        Vector("  FAKE-ROW-A", "  FAKE-ROW-B", "─" * 14, "", "› H", "  FAKE-FOOTER"),
        shown.mkString("\n")
      )
      assertEquals(shown.count(_.startsWith("─")), 1, shown.mkString("\n"))
      assertEquals(shown.count(_.contains("FAKE-ROW-A")), 1, shown.mkString("\n"))
    }
  }

  test("CLI editor: a footer that changes its text, and then goes away, keeps one rule and a blank line") {
    val live   = AtomicReference(Live(Vector.empty, busy = false, title = "dspy4s · shop"))
    val footer = AtomicReference(Option(Row.of("  FAKE-FOOTER-1")))
    val before = (1 to 5).map(i => s"FAKE-LINE-$i").mkString("", "\r\n", "\r\n")

    def ruleOver(mark: String, shown: Vector[String]): Unit =
      assertEquals(shown.count(_.startsWith("─")), 1, shown.mkString("\n"))
      val prompt = shown.indexWhere(_.startsWith(mark))
      assertEquals(prompt - shown.indexWhere(_.startsWith("─")), 2, shown.mkString("\n"))
      assertEquals(shown(prompt - 1), "", shown.mkString("\n"))
    editing(live, () => footer.get, before) { (_, writer, out, _) =>
      assert(soon(seen(out).last == "  FAKE-FOOTER-1"), seen(out).mkString("\n"))
      footer.set(Some(Row.of("  FAKE-FOOTER-2")))
      assert(soon(seen(out).last == "  FAKE-FOOTER-2"), seen(out).mkString("\n"))
      writer.write("H".getBytes(UTF_8))
      writer.flush()
      assert(soon(seen(out).exists(_.startsWith("› H"))), seen(out).mkString("\n"))
      Thread.sleep(400)
      ruleOver("› H", seen(out))
      footer.set(None)
      assert(soon(!seen(out).exists(_.contains("FAKE-FOOTER"))), seen(out).mkString("\n"))
      writer.write("i".getBytes(UTF_8))
      writer.flush()
      assert(soon(seen(out).exists(_.startsWith("› Hi"))), seen(out).mkString("\n"))
      Thread.sleep(400)
      ruleOver("› Hi", seen(out))
    }
  }

  test("CLI editor: on a terminal of tmux or screen, the line set is on before the first line, so a rule is not qqq") {
    // Live in tmux on 2026-11-16, the rule above the prompt showed as qqqq. JLine draws a box character with the code
    // of the line set (q for ─) between smacs and rmacs. In tmux and GNU screen, smacs is ^N, which selects the
    // charset G1, and G1 is the line set only after enacs (\E(B\E)0). JLine never sends enacs. JLine bundles the
    // entry of screen-256color, which is the same as tmux-256color here, so this law needs no terminfo of the system.
    val out  = ByteArrayOutputStream()
    val term = ExternalTerminal("fake", "screen-256color", ByteArrayInputStream(Array.emptyByteArray), out, UTF_8)
    assertEquals(Curses.tputs(term.getStringCapability(InfoCmp.Capability.enter_alt_charset_mode)), "\u000e")
    withHistory { history =>
      val console = EditorConsole.on(term, history, identity)
      console.printRows(Vector(Row.of(Glyphs.unicode.rule * 8, Tone.Dim)))
      term.flush()
      val text   = out.toString(UTF_8)
      val shift  = text.indexOf('\u000e')
      val enable = text.indexOf("\u001b)0")
      assert(shift >= 0, s"the rule did not use the line set: ${visible(text)}")
      assert(enable >= 0 && enable < shift, s"no enacs before the first ^N: ${visible(text)}")
    }
  }

  test("CLI editor: on xterm-256color, the rule uses the line set with no enacs, as before") {
    val out  = ByteArrayOutputStream()
    val term = ExternalTerminal("fake", "xterm-256color", ByteArrayInputStream(Array.emptyByteArray), out, UTF_8)
    withHistory { history =>
      val console = EditorConsole.on(term, history, identity)
      console.printRows(Vector(Row.of(Glyphs.unicode.rule * 8, Tone.Dim)))
      term.flush()
      val text  = out.toString(UTF_8)
      val start = text.indexOf("\u001b(0")
      assert(start >= 0 && text.indexOf("qqqqqqqq") > start, visible(text))
    }
  }

  test("CLI editor: Tab completes the commands, the lifetimes after /allow, the views and the levels of the effort") {
    val reader                              = org.jline.reader.LineReaderBuilder.builder().terminal(terminal("")).build()
    def complete(line: String): Set[String] =
      val parsed =
        org.jline.reader.impl.DefaultParser().parse(line, line.length, org.jline.reader.Parser.ParseContext.COMPLETE)
      val found = java.util.ArrayList[org.jline.reader.Candidate]()
      EditorConsole.completer.complete(reader, parsed, found)
      found.asScala.map(_.value).toSet
    assert(complete("/re").contains("/reasoning"), complete("/re").toString)
    assert(complete("/re").contains("/reasoning-display"), complete("/re").toString)
    assert(complete("/sh").contains("/show"), complete("/sh").toString)
    assert(Set("on", "off").subsetOf(complete("/inspect o")))
    assert(complete("/allow se").contains("session"), complete("/allow se").toString)
    assert(complete("/allow 12 tu").contains("turn"), complete("/allow 12 tu").toString)
    assert(complete("/reasoning-display l").contains("line"), complete("/reasoning-display l").toString)
    // The levels of the effort come from the facts of the model (CLI_SCREEN.md, 14.4).
    assert(!complete("/ef").contains("/effort"), complete("/ef").toString)
    assert(complete("/reasoning h").contains("high"), complete("/reasoning h").toString)
    assert(complete("/reasoning n").contains("none"), complete("/reasoning n").toString)
  }

  // ── The Markdown of the text of the model (CLI_SCREEN.md, 15) ──

  test("CLI editor: a span gets the color of its tone and an attribute for each mark, and with no color its marks") {
    import org.jline.utils.AttributedStyle
    val span  = Span("x", Tone.Code, Set(Mark.Bold, Mark.Italic, Mark.Underline, Mark.Strike))
    val marks = AttributedStyle.DEFAULT.bold().italic().underline().crossedOut()
    assertEquals(EditorConsole.styleOf(span, color = true), marks.foreground(AttributedStyle.MAGENTA))
    assertEquals(EditorConsole.styleOf(span, color = false), marks)
    assertEquals(EditorConsole.styleOf(Span("x", Tone.Dim), color = false), AttributedStyle.DEFAULT)
    assertEquals(
      EditorConsole.styleOf(Span("x", Tone.Good), color = true),
      AttributedStyle.DEFAULT.foreground(AttributedStyle.GREEN)
    )
  }

  test("CLI editor: the width of the rows of the editor is the columns of the terminal less one") {
    withHistory { history =>
      val writer  = PipedOutputStream()
      val console = EditorConsole.on(sized(writer, ByteArrayOutputStream()), history, identity)
      try assertEquals(console.width, 79)
      finally
        console.close()
        writer.close()
    }
  }

object ConsoleLaws:

  /** The terminal of each output of `sized`, so a law can raise a signal on it. */
  private val terminals = java.util.concurrent.ConcurrentHashMap[ByteArrayOutputStream, Terminal]()
