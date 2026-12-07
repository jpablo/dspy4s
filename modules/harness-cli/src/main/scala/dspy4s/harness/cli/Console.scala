package dspy4s.harness.cli

import org.jline.reader.impl.completer.{AggregateCompleter, ArgumentCompleter, NullCompleter, StringsCompleter}
import org.jline.reader.impl.history.DefaultHistory
import org.jline.reader.impl.{DefaultParser, LineReaderImpl}
import org.jline.reader.{Completer, EndOfFileException, LineReader, Reference, UserInterruptException}
import org.jline.keymap.KeyMap
import org.jline.terminal.{Attributes, Size, Terminal, TerminalBuilder}
import org.jline.terminal.spi.TerminalExt
import org.jline.utils.{
  AttributedString, AttributedStringBuilder, AttributedStyle, Curses, Display, InfoCmp, Status as JlineStatus
}

import java.io.{BufferedReader, IOException, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.{Executors, RejectedExecutionException, TimeUnit}
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** What the person typed: a line, a Ctrl-C on an empty line, or the end of the input. */
enum Typed derives CanEqual:
  case Text(line: String)
  case Interrupt
  case End

/** The terminal of the person for `Cli.loop` (CODE_HARNESS_DESIGN.md, 10.6): the lines that the person types, and the
  * text of the session. The loop reads on one thread and prints on another thread.
  */
trait ClientConsole extends AutoCloseable:

  /** The next line. It waits for the person. */
  def read(): Typed

  /** A masked line after `prompt`, for a key or the value of a header (docs/code-harness/PROVIDERS.md, 6.3): the line
    * shows `*` for each character, and it does not go into the history. None when the person ends the read with Ctrl-C
    * or Ctrl-D, and on a console with no masked line, as the plain console and the script mode.
    */
  def secret(prompt: String): Option[String] =
    val _ = prompt
    None

  /** True for a console with a masked line (`secret`). */
  def masks: Boolean = false

  /** Runs `run` on the terminal of the line editor, as a picker does (docs/code-harness/PROVIDERS.md, 6.1), and gives
    * its result. `run` gets the terminal, and true when the console has color. During `run`, the console reads no line
    * and draws nothing, and it prints each text after `run`. A console with no line editor gives none, and runs
    * nothing.
    */
  def onTerminal[A](run: (Terminal, Boolean) => A): Option[A] =
    val _ = run
    None

  /** Prints `text`, above the line that the person types when the console has one. */
  def print(text: String): Unit

  /** Runs `action` at each Ctrl-C that comes while no read waits, for example during `/wait`. A console with no such
    * key does nothing.
    */
  def onInterrupt(action: () => Unit): Unit = ()

  /** True for a console with the screen of CLI_SCREEN.md: the live block, the footer, and the rows with tones. */
  def rich: Boolean = false

  /** The glyphs of the rows of this console. */
  def glyphs: Glyphs = Glyphs.unicode

  /** The width of the rows of the Markdown of the model in columns (CLI_SCREEN.md, 15). A console with no width gives
    * `Int.MaxValue`, and no row wraps.
    */
  def width: Int = Int.MaxValue

  /** Prints `rows` above the line that the person types. A console with no tones prints the plain text of the rows. */
  def printRows(rows: Vector[Row]): Unit = if rows.nonEmpty then print(rows.map(_.plain).mkString("\n"))

  /** Sets where the console reads the live block and the footer. A console with no line editor reads nothing. */
  def watch(live: () => Live, footer: Int => Option[Row]): Unit =
    val _ = (live, footer)

  /** Runs `action` at each Ctrl-O. A console with no such key does nothing. */
  def onDetail(action: () => Unit): Unit =
    val _ = action

  def close(): Unit = ()

/** A console on plain streams, with no line editor: for a script, a pipe and the laws. An error of `in` is the end of
  * the input.
  */
final class PlainConsole(in: BufferedReader, out: PrintStream) extends ClientConsole:

  def read(): Typed =
    try Option(in.readLine()).fold(Typed.End)(Typed.Text(_))
    catch case _: IOException => Typed.End

  def print(text: String): Unit = out.synchronized(out.println(text))

/** A console with the line editor of JLine, for a person at a terminal (10.6), with the screen of CLI_SCREEN.md.
  *
  *   - The person can edit the line, and the up and down keys give the earlier lines. Tab completes the commands, the
  *     lifetimes after `/allow` and the views after `/reasoning-display` (`completer`).
  *   - The history file keeps the lines after `mask`, so a known secret does not go into the file (5.6).
  *   - Enter after an odd number of `\` at the end of the line changes the last `\` into a new line, and the line goes
  *     on. A paste goes into the line as it is, so a pasted `\` stays.
  *   - The editor turns off the signals of the terminal (ISIG), so Ctrl-C is a key and never a signal. Ctrl-C on an
  *     empty line gives `Interrupt`. Ctrl-C on a line with text clears the text, and the read goes on. A Ctrl-C while
  *     no read waits stays in the input, and the next read gets it. So the terminal never sends SIGINT to the process
  *     group, which holds the wrappers of the jobs (10.3). A SIGINT from outside, as `kill -INT`, runs the action of
  *     `onInterrupt`.
  *   - Ctrl-D on an empty line gives `End`. Ctrl-O runs the action of `onDetail`.
  *   - `print` and `printRows` write above the live block, so the text of the session does not break the line of the
  *     person.
  *   - The live block (`watch`) and a rule are above the blank line and `› `. JLine changes the line of a read only
  *     with its lock, so a timer redraws it every `FrameMillis` through the widget `BusyWidget`, when it changed. A `%`
  *     of a row stays as it is. Before Enter accepts a line, and before a Ctrl-C on an empty line ends the read, the
  *     blank line and `› ` replace the full prompt (`finish`). In a live run of 2026-11-16, a Ctrl-C during a turn left
  *     a frozen copy of the live block above the result of the stop.
  *   - The footer is one line of a JLine `Status` at the bottom of the terminal. The status gets this row when the
  *     console starts, and it keeps it with a blank row when there is no footer. So its height does not change during a
  *     read.
  *   - At a resize of the window, the reader draws the full prompt again from its first row, with the rows of the new
  *     width (`Reader`).
  *   - During a turn the cursor is a blinking block, and the window title is the title of the live block.
  *   - With `color` off, each tone has no color.
  *   - `close` first ends a read that waits, at most `CloseWait`. So JLine turns off the modes that its read turned on,
  *     for example bracketed paste, before the terminal goes back to the shell. It gives the cursor its shape back, and
  *     it removes the footer. A read after `close` gives `End`.
  */
final class EditorConsole private (
    reader             : LineReaderImpl,
    color              : Boolean,
    inputBackground    : Option[EditorConsole.InputBackground],
    override val glyphs: Glyphs
) extends ClientConsole:
  import EditorConsole.*

  private val terminal          = reader.getTerminal
  private val lock              = Object()
  private var reading           = false // only with `lock`
  @volatile private var closing = false

  // Where the console reads the screen, and what the terminal shows now.
  @volatile private var liveOf: () => Live           = () => Idle
  @volatile private var footerOf: Int => Option[Row] = _ => None
  @volatile private var detailAction: () => Unit     = () => ()
  @volatile private var shownPrompt                  = ""
  @volatile private var shownTitle                   = ""
  @volatile private var shownFooter                  = AttributedString.EMPTY
  @volatile private var ending                       = false                // from `finish` to the next read
  @volatile private var secretPrompt                 = Option.empty[String] // the prompt of a masked read
  // The texts that come while a picker has the terminal (`onTerminal`), or none with no picker. Only with `heldLock`.
  private val heldLock                     = Object()
  private var held: Option[Vector[String]] = None
  private val blinking                     = AtomicBoolean(false)
  private val status                       = Try(Option(JlineStatus.getStatus(terminal))).toOption.flatten
  // The footer gets its row before the first read draws its prompt (`showFooter`).
  showFooter(AttributedString.EMPTY)

  private val ticker = Executors.newSingleThreadScheduledExecutor { task =>
    Thread.ofPlatform().daemon(true).name("harness-cli-screen").unstarted(task)
  }

  reader.getWidgets.put(BusyWidget, () => redraw(force = false)): Unit
  reader.getWidgets.put(ResizeWidget, () => resized()): Unit
  reader.getWidgets.put(
    DetailWidget,
    () =>
      Try(detailAction()): Unit
      redraw(force = true)
  ): Unit
  Vector(LineReader.EMACS, LineReader.MAIN).flatMap(name => Option(reader.getKeyMaps.get(name))).foreach(
    _.bind(Reference(DetailWidget), KeyMap.ctrl('O'))
  )
  private val accept = reader.getWidgets.get(LineReader.ACCEPT_LINE)
  reader.getWidgets.put(
    LineReader.ACCEPT_LINE,
    () =>
      goesOn(reader) || {
        finish()
        accept.apply()
      }
  ): Unit
  // The Ctrl-C key: ISIG is off, so the key comes to the widget INTERRUPT, and not to a signal (`EditorConsole.on`).
  private val interrupt = reader.getWidgets.get(LineReader.INTERRUPT)
  reader.getWidgets.put(
    LineReader.INTERRUPT,
    () =>
      val buffer = reader.getBuffer
      if buffer.length > 0 then
        // The read goes on with an empty line. No copy of the live block goes into the history.
        buffer.clear(): Unit
        reader.getHistory.moveToEnd()
        true
      else
        finish()
        interrupt.apply()
  ): Unit
  ticker.scheduleAtFixedRate(() => tick(), FrameMillis, FrameMillis, TimeUnit.MILLISECONDS): Unit

  override def rich: Boolean = true

  override def masks: Boolean = true

  /** The columns of the terminal less one, the width of the rows of the live block. */
  override def width: Int = columns() - 1

  def read(): Typed =
    val go = lock.synchronized {
      if !closing then reading = true
      !closing
    }
    if !go then Typed.End
    else
      try typedLine()
      finally lock.synchronized {
          reading = false
          lock.notifyAll()
        }

  /** A masked line: the prompt `prompt` in place of the live block, a `*` for each character, and no line in the
    * history. A Ctrl-C or a Ctrl-D ends the read with no line.
    */
  override def secret(prompt: String): Option[String] =
    val go = lock.synchronized {
      if !closing then reading = true
      !closing
    }
    if !go then None
    else
      val shown = prompt.replace("%", "%%")
      secretPrompt = Some(shown)
      try
        shownPrompt = shown
        ending = false
        Some(reader.readLine(shown, '*'))
      catch case _: UserInterruptException | _: EndOfFileException => None
      finally
        secretPrompt = None
        lock.synchronized {
          reading = false
          lock.notifyAll()
        }

  /** One line. The Ctrl-C key on a line with text only clears the text, so the read goes on (the widget `INTERRUPT`). A
    * signal INT during the read ends it: `close` then gives `End`, and else a line with text starts a new read.
    */
  @tailrec private def typedLine(): Typed =
    val typed =
      val live   = current()
      val prompt = promptOf(live)
      shownPrompt = prompt
      ending = false
      cursor(live.busy)
      title(live.title)
      try Some(Typed.Text(reader.readLine(prompt, "", null: Character, null: String)))
      catch
        case e: UserInterruptException =>
          if closing then Some(Typed.End) else Option.when(Option(e.getPartialLine).forall(_.isEmpty))(Typed.Interrupt)
        case _: EndOfFileException => Some(Typed.End)
    typed match
      case Some(result) => result
      case None         => typedLine()

  def print(text: String): Unit =
    heldLock.synchronized {
      held match
        case Some(texts) => held = Some(texts :+ text)
        case None        => printNow(text)
    }

  private def printNow(text: String): Unit =
    if !closing then
      try reader.printAbove(text)
      catch case _: IllegalStateException => () // The terminal closed during the print.

  /** The terminal goes to `run` with no read of a line. The ticker draws only during a read (`tick`), so it draws
    * nothing during `run`. A text of the feed waits in `held` until `run` ends, so no print goes into the rows of the
    * picker.
    */
  override def onTerminal[A](run: (Terminal, Boolean) => A): Option[A] =
    val go = lock.synchronized {
      if !closing then reading = true
      !closing
    }
    if !go then None
    else
      heldLock.synchronized { held = Some(Vector.empty) }
      try Some(run(terminal, color))
      finally
        heldLock.synchronized {
          val texts = held.getOrElse(Vector.empty)
          held = None
          texts.foreach(printNow)
        }
        lock.synchronized {
          reading = false
          lock.notifyAll()
        }

  /** Prints `rows` above the live block. The loop changes the screen before it prints, and JLine draws the prompt again
    * after a print. So the console first sets the prompt of the new screen, and the print shows it. Else a row that
    * ends the turn, for example `Done`, would come with the old status line under it.
    */
  override def printRows(rows: Vector[Row]): Unit =
    if rows.nonEmpty then
      tick()
      val width = columns()
      val text  = rows.map { row =>
        val line = styled(row)
        inputBackground match
          case Some(background) if row.spans.exists(_.tone == Tone.Input) =>
            background.fill(line, width, 1, replay = true).toAnsi(terminal)
          case _ => line.toAnsi(terminal)
      }
      print(text.mkString("\n"))

  override def onInterrupt(action: () => Unit): Unit =
    terminal.handle(Terminal.Signal.INT, _ => if !closing then action()): Unit

  override def watch(live: () => Live, footer: Int => Option[Row]): Unit =
    liveOf = live
    footerOf = footer
    kick()

  override def onDetail(action: () => Unit): Unit = detailAction = action

  /** Redraws the screen at once, not at the next tick. */
  private def kick(): Unit =
    try ticker.execute(() => tick())
    catch case _: RejectedExecutionException => () // The console closed.

  /** Redraws the line of a read that waits. With no read, the next read shows the screen. */
  private def tick(): Unit =
    if !closing then
      try reader.callWidget(BusyWidget)
      catch case _: IllegalStateException => () // No read waits.

  /** The widget of `tick`: the live block and the rule as the prompt, the footer, the cursor and the title. It runs
    * with the lock of the reader. It redraws the line only when the prompt changed, or with `force`. After `finish`, it
    * does nothing until the next read.
    */
  private def redraw(force: Boolean): Boolean =
    if !ending then
      val live   = current()
      val prompt = secretPrompt.getOrElse(promptOf(live))
      cursor(live.busy)
      title(live.title)
      footer()
      if force || prompt != shownPrompt then
        shownPrompt = prompt
        reader.setPrompt(prompt)
        reader.setRightPrompt("")
        reader.callWidget(LineReader.REDISPLAY)
    true

  /** Draws the input with a blank line above it at the end of a read. A masked read keeps its own prompt, so the screen
    * tells what the stars are. Enter and a Ctrl-C on an empty line call it. Until the next read, the timer draws no
    * live block (`ending`), because JLine draws the line one more time at the end of the read.
    */
  private def finish(): Unit =
    ending = true
    val prompt = secretPrompt.getOrElse(inputPrompt)
    reader.setPrompt(prompt)
    shownPrompt = prompt
    reader.callWidget(LineReader.REDISPLAY)

  /** The widget of a resize: it sets the prompt of the new width, and JLine then draws it (`Reader`). So no row of the
    * old width wraps on a smaller window.
    */
  private def resized(): Boolean =
    val prompt = secretPrompt.getOrElse(promptOf(current()))
    shownPrompt = prompt
    reader.setPrompt(prompt)
    true

  /** The live block now. A failed read of the screen shows no live block. */
  private def current(): Live = Try(liveOf()).getOrElse(Idle)

  /** The full prompt has the rows of the live block, cut to the width of the terminal, the rule, a blank line and `› `.
    * JLine reads a `%` of a prompt as a pattern, so each `%` is `%%`.
    */
  private def promptOf(live: Live): String =
    val width = columns() - 1
    val rule  = Row.of(glyphs.rule * width, Tone.Dim)
    ((live.rows :+ rule).map(row => styled(row).columnSubSequence(0, width).toAnsi(terminal)) :+ inputPrompt)
      .mkString("\n")
      .replace("%", "%%")

  /** A blank line and the prompt mark `› ` on the input background. */
  private def inputPrompt: String = "\n" + ansi(Row.of(s"${glyphs.prompt} ", Tone.InputMark))

  private def columns(): Int =
    val width = terminal.getSize.getColumns
    if width > 0 then width else DefaultColumns

  /** Shows the footer of `footerOf`, when its line changed. The line is cut to the width, so a resize can change it. */
  private def footer(): Unit =
    val line = footerLine(Try(footerOf(columns() - 1)).toOption.flatten)
    if !line.equals(shownFooter) then showFooter(line)

  /** The line of the footer `row`, cut to the width of the terminal, or a blank line for no footer. */
  private def footerLine(row: Option[Row]): AttributedString =
    row.fold(AttributedString.EMPTY)(r => styled(r).columnSubSequence(0, columns() - 1))

  /** Shows `line` in the status. For no footer, the line is blank, so the status always has one row. When the height of
    * the status changes during a read, JLine forgets the lines that it drew (`LineReaderImpl.redisplay`). It then draws
    * the full prompt again from the row of the cursor. That row is the last row of the prompt, so the old live block
    * and the old rule stay above it.
    */
  private def showFooter(line: AttributedString): Unit =
    shownFooter = line
    status.foreach(s => Try(s.update(Vector(line).asJava)): Unit)

  /** Sets the title of the window, when it changed. The title has no control character (`Screen.live`). */
  private def title(text: String): Unit =
    if text.nonEmpty && text != shownTitle then
      shownTitle = text
      Try {
        terminal.writer().write(s"\u001b]0;$text\u0007")
        terminal.flush()
      }: Unit

  /** Sets the cursor to a blinking block, or gives it the shape of the terminal, when that is a change. */
  private def cursor(blink: Boolean): Unit =
    if blinking.compareAndSet(!blink, blink) then
      Try {
        terminal.writer().write(if blink then BlinkingBlock else CursorDefault)
        terminal.flush()
      }: Unit

  /** The text of `row` with the codes of its tones, for `printAbove`. */
  private def ansi(row: Row): String = styled(row).toAnsi(terminal)

  /** `row` with the style of each span (`styleOf`). */
  private def styled(row: Row): AttributedString =
    val builder = AttributedStringBuilder()
    row.spans.foreach(span => builder.styled(styleOf(span, color), span.text))
    builder.toAttributedString

  /** Ends a read that waits, saves the history, and gives the terminal back to the shell. A second call does nothing.
    */
  override def close(): Unit =
    val first = lock.synchronized {
      val was = closing
      closing = true
      !was
    }
    if first then
      ticker.shutdownNow(): Unit
      val deadline = System.nanoTime() + CloseWait
      lock.synchronized {
        // The read may not wait for a key yet, so the interrupt comes again until the read ends.
        while reading && System.nanoTime() < deadline do
          Try(terminal.raise(Terminal.Signal.INT)): Unit
          lock.wait(50)
      }
      Try(reader.getHistory.save()): Unit
      // `Status.close` gives back only the scroll region, and the text of the footer stays on the last row. So the
      // console first removes the row of the status with an update with no lines, as `Status.hide` does.
      val footerShown = status.exists(_.size > 0)
      status.foreach { s =>
        Try(s.update(java.util.Collections.emptyList())): Unit
        Try(s.close()): Unit
      }
      // A read that ends turns off the modes that it turned on. At a SIGTERM, the shutdown hook of JLine can close the
      // terminal before that, so the client turns the modes off too, and it clears the last row, which has the footer.
      // When the terminal is closed, the text goes to the standard output, which is the same terminal.
      val off = Try {
        terminal.writer().write(BracketedPasteOff + CursorDefault)
        terminal.puts(InfoCmp.Capability.keypad_local): Unit
        terminal.flush()
      }
      if off.isFailure then
        Try {
          System.out.print(BracketedPasteOff + CursorDefault + KeypadLocal + (if footerShown then ClearLastRow else ""))
          System.out.flush()
        }: Unit
      Try(terminal.close()): Unit

object EditorConsole:

  /** The prompt of each line after a line that ends with `\`. */
  private val GoesOn    = "  "
  private val MostLines = 1000

  /** The text that turns bracketed paste off, and the text of an xterm that turns the mode of the keypad off. */
  private val BracketedPasteOff = "\u001b[?2004l"
  private val KeypadLocal       = "\u001b[?1l\u001b>"

  /** The text that clears the last row of the screen and keeps the cursor where it is. The terminal moves a cursor to
    * row 999 only as far as its last row.
    */
  private val ClearLastRow = "\u001b7\u001b[999;1H\u001b[2K\u001b8"

  /** The texts that make the cursor a blinking block and that give it the shape of the terminal (DECSCUSR). */
  private val BlinkingBlock = "\u001b[1 q"
  private val CursorDefault = "\u001b[0 q"

  /** The names of the widgets that redraw the screen, that switch the detail and that set the prompt after a resize,
    * and the time between two redraws.
    */
  private val BusyWidget   = "dspy4s-screen"
  private val DetailWidget = "dspy4s-detail"
  private val ResizeWidget = "dspy4s-resize"
  private val FrameMillis  = 125L

  /** The width of a terminal that gives no width. */
  private val DefaultColumns = 80

  /** The live block of a session with no open turn. */
  private val Idle = Live(Vector.empty, busy = false, title = "")

  /** The longest wait of `close` for a read to end, in nanoseconds. */
  private val CloseWait = 2_000_000_000L

  /** Moves each background channel 5 percent toward the opposite end of the brightness range. */
  private[cli] def tintBackground(rgb: Int): Int =
    val red                     = (rgb >> 16) & 0xff
    val green                   = (rgb >> 8) & 0xff
    val blue                    = rgb & 0xff
    val target                  = if red * 299 + green * 587 + blue * 114 < 128_000 then 255 else 0
    def tint(channel: Int): Int = (channel * 19 + target + 10) / 20
    (tint(red) << 16) | (tint(green) << 8) | tint(blue)

  private def inputBackgroundOf(terminal: Terminal, color: Boolean): Option[InputBackground] =
    Option.when(color && Option(terminal.getNumericCapability(InfoCmp.Capability.max_colors)).exists(_.intValue > 0)) {
      // Read the terminal's color response before the line editor starts.
      val reported = terminal match
        case system: TerminalExt if system.getSystemStream != null =>
          Try {
            val attributes = system.enterRawMode()
            try system.getDefaultBackgroundColor()
            finally system.setAttributes(attributes)
          }.getOrElse(-1)
        case _ => -1
      val base =
        if reported >= 0 then reported
        else
          val palette = terminal.getPalette
          Option(terminal.getenv("COLORFGBG")).flatMap(_.split(';').lastOption)
            .flatMap(_.toIntOption).filter(i => i >= 0 && i < palette.getLength)
            .map(palette.getColor).getOrElse(0x101010)
      InputBackground(terminal, AttributedStyle.DEFAULT.backgroundRgb(tintBackground(base)))
    }

  /** Fills the physical rows of the input. Only explicit newlines count toward the end of the input. */
  private final class InputBackground(terminal: Terminal, shade: AttributedStyle):
    // tmux honors the background on erase even when its terminfo entry omits BCE.
    val eraseLine: Option[String] = Option(Curses.tputs(terminal.getStringCapability(InfoCmp.Capability.clr_eol)))
      .filter(_ =>
        terminal.getBooleanCapability(InfoCmp.Capability.back_color_erase) || terminal.getenv("TMUX") != null
      )

    def fill(text: AttributedString, columns: Int, logicalLines: Int, replay: Boolean): AttributedString =
      val result    = AttributedStringBuilder(text.length())
      var remaining = logicalLines
      val rows      = text.columnSplitLength(terminal, columns, true, true).asScala
      rows.foreach { row =>
        if remaining <= 0 then result.append(row): Unit
        else
          val newline = row.length() > 0 && row.charAt(row.length() - 1) == '\n'
          val content = if newline then row.subSequence(0, row.length() - 1) else row
          val padding = (columns - content.columnLength(terminal)).max(0)
          result.style(shade).append(content): Unit
          if padding > 0 then
            eraseLine match
              case Some(erase) if replay => result.styled(shade.hidden(), erase): Unit
              case None                  => result.append(' ', padding): Unit
              case _                     => () // The editor fills the tail after JLine draws the text.
          result.style(AttributedStyle.DEFAULT): Unit
          if newline then
            result.append('\n'): Unit
            remaining -= 1
      }
      result.toAttributedString

    def hasShade(row: AttributedString): Boolean =
      row.length() > 0 && (row.styleAt(0).getStyle & shade.getMask) == shade.getStyle

    def shadedErase(erase: String): String = AttributedString(erase, shade.hidden()).toAnsi(terminal)

  /** JLine diffs the text first. Paint the empty cells afterward so a deletion cannot clear the tint and a resize only
    * reflows the text.
    */
  private final class InputDisplay(term: Terminal, background: InputBackground, erase: String)
      extends Display(term, false):
    private val shadedErase = background.shadedErase(erase)
    private var shadedRows  = Set.empty[Int]

    override def update(lines: java.util.List[AttributedString], cursor: Int, flush: Boolean): Unit =
      super.update(lines, cursor, false)
      val savedCursor = cursorPos
      val nextShaded  = Set.newBuilder[Int]
      lines.asScala.iterator.take(rows).zipWithIndex.foreach { (line, row) =>
        val shaded = background.hasShade(line)
        if shaded then nextShaded += row
        if shaded || shadedRows.contains(row) then
          val text =
            if line.length() > 0 && line.charAt(line.length() - 1) == '\n' then
              line.subSequence(0, line.length() - 1)
            else line
          val end = text.columnLength(term)
          if end < columns then
            moveVisualCursorTo(row * columns1 + end): Unit
            term.writer().write(if shaded then shadedErase else erase)
      }
      shadedRows = nextShaded.result()
      moveVisualCursorTo(savedCursor, lines)
      if flush then term.flush()

  /** The style of `span`: the style of its tone when `color` is on, and an attribute for each of its marks, also when
    * `color` is off (CLI_SCREEN.md, 15). no-color.org is about colors only.
    */
  private[cli] def styleOf(span: Span, color: Boolean): AttributedStyle =
    span.marks.foldLeft(if color then toneStyle(span.tone) else AttributedStyle.DEFAULT) { (style, mark) =>
      mark match
        case Mark.Bold      => style.bold()
        case Mark.Italic    => style.italic()
        case Mark.Underline => style.underline()
        case Mark.Strike    => style.crossedOut()
    }

  /** The ANSI style of each tone. The input background is set when the rows are drawn. */
  private def toneStyle(tone: Tone): AttributedStyle =
    tone match
      case Tone.Plain     => AttributedStyle.DEFAULT
      case Tone.Dim       => AttributedStyle.DEFAULT.faint()
      case Tone.Accent    => AttributedStyle.DEFAULT.foreground(AttributedStyle.CYAN)
      case Tone.Good      => AttributedStyle.DEFAULT.foreground(AttributedStyle.GREEN)
      case Tone.Bad       => AttributedStyle.DEFAULT.foreground(AttributedStyle.RED)
      case Tone.Warn      => AttributedStyle.DEFAULT.foreground(AttributedStyle.YELLOW)
      case Tone.Code      => AttributedStyle.DEFAULT.foreground(AttributedStyle.MAGENTA)
      case Tone.Input     => AttributedStyle.DEFAULT
      case Tone.InputMark => AttributedStyle.DEFAULT.foreground(AttributedStyle.CYAN | AttributedStyle.BRIGHT)

  /** The completion of a line with the default levels of the effort (`completerOf`). */
  private[cli] val completer: Completer = completerOf(() => ModelFacts.unknown.choices)

  /** The completion of a line: each command, the lifetimes after `/allow`, the views after `/reasoning-display`, and
    * the levels of the reasoning effort after `/reasoning`, which `levels` gives at each completion (CLI_SCREEN.md,
    * 14.4).
    */
  private[cli] def completerOf(levels: () => Vector[String], names: () => Vector[String] = () => Vector.empty)
      : Completer =
    val words = commandHelp.map(_._1.takeWhile(_ != ' ')).distinct
      .filterNot(Set("/allow", "/reasoning-display", "/reasoning", "/model", "/models", "/providers", "/inspect"))
    val shown = new java.util.function.Supplier[java.util.Collection[String]]:
      def get(): java.util.Collection[String] = levels().asJava
    val models = new java.util.function.Supplier[java.util.Collection[String]]:
      def get(): java.util.Collection[String] = names().asJava
    val modelWords    = StringsCompleter("--all", "enable", "disable", "add", "refresh", "default")
    val providerWords = StringsCompleter("add", "key", "url", "header", "enable", "disable", "remove", "import")
    // `/models enable A B`: the names are free, so this completer does not check the words before the last one.
    val enabled = ArgumentCompleter(
      StringsCompleter("/models"),
      StringsCompleter("enable", "disable", "default"),
      StringsCompleter(models)
    )
    enabled.setStrict(false)
    val lifetimes = StringsCompleter("once", "turn", "session")
    // `/allow N once`: the number is free text, so this completer does not check the words before the lifetime.
    val numbered =
      ArgumentCompleter(StringsCompleter("/allow"), NullCompleter.INSTANCE, lifetimes, NullCompleter.INSTANCE)
    numbered.setStrict(false)
    AggregateCompleter(
      ArgumentCompleter(StringsCompleter("/inspect"), StringsCompleter("on", "off"), NullCompleter.INSTANCE),
      ArgumentCompleter(StringsCompleter("/allow"), lifetimes, NullCompleter.INSTANCE),
      numbered,
      ArgumentCompleter(
        StringsCompleter("/reasoning-display"),
        StringsCompleter(ReasoningView.values.map(_.toString.toLowerCase)*),
        NullCompleter.INSTANCE
      ),
      ArgumentCompleter(StringsCompleter("/reasoning"), StringsCompleter(shown), NullCompleter.INSTANCE),
      // The full names and the ids of the enabled models (docs/code-harness/PROVIDERS.md, 6.1).
      ArgumentCompleter(StringsCompleter("/model"), StringsCompleter(models), NullCompleter.INSTANCE),
      enabled,
      ArgumentCompleter(StringsCompleter("/models"), modelWords, NullCompleter.INSTANCE),
      ArgumentCompleter(StringsCompleter("/providers"), providerWords, NullCompleter.INSTANCE),
      ArgumentCompleter(StringsCompleter(words*), NullCompleter.INSTANCE)
    )

  /** A console on the terminal of this process, or none when the input or the output is not a terminal, for example a
    * pipe. The caller then uses `PlainConsole`. A terminal with no UTF-8 gets the ASCII glyphs.
    *
    * JLine asks the terminal for its modes in `build`, and it reads the answers from the input. A line that the person
    * types before the end of `build` is lost. So the client makes its console before it starts the host, and it tells
    * the person to type only after that.
    */
  def system(
      history: Path,
      mask   : String => String,
      color  : Boolean              = true,
      levels : () => Vector[String] = () => ModelFacts.unknown.choices,
      names  : () => Vector[String] = () => Vector.empty
  ): Option[EditorConsole] =
    // With software signals, JLine 4 raises INT for a Ctrl-C key and also passes the key on, so one Ctrl-C comes two
    // times. The editor needs only the key. A value that the person set stays.
    if System.getProperty(TerminalBuilder.PROP_SOFTWARE_SIGNALS) == null then
      System.setProperty(TerminalBuilder.PROP_SOFTWARE_SIGNALS, "false"): Unit
    // On JDK 21 a pipe gives no `System.console()`, so the client does not start JLine for a pipe. On a later JDK the
    // console can exist for a pipe too, and JLine then gives a dumb terminal.
    Option(System.console())
      .flatMap(_ =>
        Try(TerminalBuilder.builder().name("dspy4s-harness").system(true).dumb(true).encoding(UTF_8).build()).toOption
      )
      .flatMap { terminal =>
        if terminal.getType == Terminal.TYPE_DUMB || terminal.getType == Terminal.TYPE_DUMB_COLOR then
          terminal.close()
          None
        else
          val glyphs = if UTF_8.equals(terminal.encoding()) then Glyphs.unicode else Glyphs.ascii
          Some(on(terminal, history, mask, color, glyphs, levels, names))
      }

  /** A console on `terminal`, with its history in the file `history`. Each line goes through `mask` before it goes into
    * the history. Tab after `/reasoning` completes the levels that `levels` gives. If the terminal has `enacs`, `on`
    * sends it one time, so the box characters show correctly in tmux and GNU screen.
    */
  def on(
      terminal: Terminal,
      history : Path,
      mask    : String => String,
      color   : Boolean              = true,
      glyphs  : Glyphs               = Glyphs.unicode,
      levels  : () => Vector[String] = () => ModelFacts.unknown.choices,
      names   : () => Vector[String] = () => Vector.empty
  ): EditorConsole =
    // The client does not split a line into words, so a quote does not hold the line open, and a `\` before the end of
    // the line is a plain character.
    val parser = DefaultParser()
    parser.setEofOnUnclosedQuote(false)
    parser.setEofOnEscapedNewLine(false)
    val variables = java.util.HashMap[String, AnyRef]()
    variables.put(LineReader.HISTORY_FILE, history): Unit
    variables.put(LineReader.HISTORY_FILE_SIZE, Integer.valueOf(MostLines)): Unit
    variables.put(LineReader.HISTORY_SIZE, Integer.valueOf(MostLines)): Unit
    variables.put(LineReader.SECONDARY_PROMPT_PATTERN, GoesOn): Unit
    // The client makes the reader as `LineReaderBuilder.build` does. The builder gives only the interface, the live
    // block needs `setPrompt` of the implementation, and a resize needs the subclass `Reader`.
    val background = inputBackgroundOf(terminal, color)
    val reader     = Reader(terminal, variables, background)
    reader.setHistory(MaskedHistory(mask))
    reader.setParser(parser)
    reader.setCompleter(completerOf(levels, names))
    // With no event expansion, a `!` in a message stays as it is, and JLine keeps each `\`.
    reader.option(LineReader.Option.DISABLE_EVENT_EXPANSION, true): Unit
    // With no signals, a Ctrl-C is a key. A read of JLine keeps these attributes, and it gives them back at its end.
    // The close of a system terminal gives the shell the attributes from before the client.
    val attributes = terminal.getAttributes
    attributes.setLocalFlag(Attributes.LocalFlag.ISIG, false)
    terminal.setAttributes(attributes)
    // JLine draws a box character between smacs and rmacs, and it never sends enacs. In tmux and GNU screen, smacs is
    // ^N, so without enacs a rule shows as q. A terminal with no enacs, for example xterm-256color, gets nothing.
    if terminal.puts(InfoCmp.Capability.ena_acs) then terminal.flush()
    EditorConsole(reader, color, background, glyphs)

  /** At Enter after an odd number of `\` at the end of the line, the last `\` becomes a new line, and the line goes on.
    * An even number is a text that ends with `\`, so Enter sends it. A paste does not come here.
    */
  private def goesOn(reader: LineReader): Boolean =
    val buffer  = reader.getBuffer
    val slashes = buffer.toString.reverseIterator.takeWhile(_ == '\\').size
    if buffer.cursor == buffer.length && slashes % 2 == 1 then
      buffer.backspace(): Unit
      buffer.write("\n")
      true
    else false

  /** A history that keeps each line after `mask`. A masked read (`secret`) adds no line: JLine gives its masking
    * callback the line, and the callback gives none.
    */
  private final class MaskedHistory(mask: String => String) extends DefaultHistory:
    override def add(time: Instant, line: String): Unit = super.add(time, mask(line))

  /** A reader that draws the full prompt again from its first row at a resize of the window.
    *
    * At a resize with a status, `LineReaderImpl.handleSignal` makes a new display, and it draws the full prompt again
    * from the cursor, as if the cursor were at the start of the prompt. The cursor of the editor is on the last row of
    * its prompt, after the text of the person. So this reader first gives the new size to the old display: a terminal
    * wraps the long rows again at the new width, and the display does the same. It then erases the rows of the prompt
    * and puts the cursor at the start of the prompt, as `printAbove` does. Last, the widget `ResizeWidget` sets the
    * prompt of the new width, and JLine draws it.
    */
  private final class Reader(
      term      : Terminal,
      values    : java.util.Map[String, AnyRef],
      background: Option[InputBackground]
  ) extends LineReaderImpl(term, "dspy4s-harness", values):

    // JLine measures the cursor from the real buffer. It uses this copy for drawing the input and completion rows.
    override def getDisplayedBufferWithPrompts(secondary: java.util.List[AttributedString]): AttributedString =
      val displayed = super.getDisplayedBufferWithPrompts(secondary)
      background match
        case Some(shade) if maskingCallback == null && prompt.length() > 0 && size.getColumns > 0 =>
          shade.eraseLine.foreach { erase =>
            if !display.isInstanceOf[InputDisplay] then
              val inputDisplay = InputDisplay(terminal, shade, erase)
              inputDisplay.setDelayLineWrap(display.delayLineWrap())
              inputDisplay.resize(size)
              display = inputDisplay
          }
          val start  = prompt.toString.lastIndexOf('\n') + 1
          val input  = displayed.subSequence(start, displayed.length())
          val filled = shade.fill(input, size.getColumns, secondary.size() + 1, replay = false)
          AttributedStringBuilder(start + filled.length()).append(displayed, 0, start).append(filled).toAttributedString
        case _ => displayed

    // The monitor comes before the lock, as in `handleSignal` and `redisplay` of JLine. The lock keeps the timer out
    // until JLine draws the prompt again.
    override protected def handleSignal(signal: Terminal.Signal): Unit =
      synchronized {
        lock.lock()
        try
          if Terminal.Signal.WINCH.equals(signal) && isReading then
            val grid = terminal.getBufferSize
            if redraws(grid) then
              Option(display).foreach { old =>
                old.resize(grid)
                old.update(java.util.Collections.emptyList(), 0)
              }
              callWidget(ResizeWidget)
          super.handleSignal(signal)
        finally lock.unlock()
      }

    /** True when JLine draws the full prompt again at a resize to `grid`: the size changes, and the status has rows. */
    private def redraws(grid: Size): Boolean =
      val changed = grid.getRows != size.getRows || grid.getColumns != size.getColumns
      changed && Option(JlineStatus.getStatus(terminal, false)).exists(_.size > 0)
