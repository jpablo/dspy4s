package dspy4s.harness.cli

import dspy4s.harness.kernel.SessionId
import org.jline.keymap.{BindingReader, KeyMap}
import org.jline.terminal.{Attributes, Size, Terminal, TerminalBuilder}
import org.jline.utils.{AttributedString, AttributedStringBuilder, Display}
import org.jline.utils.InfoCmp.Capability

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import scala.jdk.CollectionConverters.*
import scala.util.Try

/** The state of the picker of `--resume`: the text of the search, the scope (each folder with `all`, else the folder of
  * the client), the place of the selected session among the shown sessions, and the place of the first row of the
  * window.
  */
final case class Pick(query: String = "", all: Boolean = false, at: Int = 0, top: Int = 0) derives CanEqual

/** A key of the picker. `Typed` holds the text of a key that types. */
enum PickKey derives CanEqual:
  case Up, Down, PageUp, PageDown, Enter, Escape, Backspace, Toggle
  case Typed(text: String)

/** What a key of a picker gives: the next state, the item to open, or the end with no item. The picker of `--resume`
  * opens a session, and the picker of `/model` a model.
  */
enum PickNext[+A] derives CanEqual:
  case Stay(pick: Pick) extends PickNext[Nothing]
  case Open(item: A)
  case Cancel extends PickNext[Nothing]

/** The picker of `--resume` (the request of 2026-12-03), as the picker of `claude --resume`: a list of the sessions of
  * the folder of the client, with a search. The arrow keys move the selection, a typed text searches the sessions,
  * Ctrl+A switches between the folder and each folder, Enter opens the selected session, and Esc or Ctrl-C ends with
  * none. The state and its steps are pure (`step`, `rowsOf`), and `run` gives them the keys of the terminal.
  */
object Picker:

  /** The sessions that the picker shows for `pick`: the sessions of `folder` with a message, or each session with
    * `all`, whose `searchText` holds the search in lower case. The order of `listed` stays.
    */
  def shown(listed: Vector[Listed], folder: String, pick: Pick): Vector[Listed] =
    val scope = if pick.all then listed else listed.filter(l => l.folder == folder && l.message.nonEmpty)
    val query = pick.query.trim.toLowerCase(Locale.ROOT)
    if query.isEmpty then scope else scope.filter(_.searchText.contains(query))

  /** The first state: the folder, or each folder when no session of the folder has a message. */
  def start(listed: Vector[Listed], folder: String): Pick =
    Pick(all = !listed.exists(l => l.folder == folder && l.message.nonEmpty))

  /** The step of `key` from `pick`, for a window of `window` rows. A move stops at the first and the last session. A
    * typed text and Backspace change the search, and select the first session. Ctrl+A keeps the selected session when
    * the other scope shows it. Enter with no shown session does nothing.
    */
  def step(pick: Pick, key: PickKey, listed: Vector[Listed], folder: String, window: Int): PickNext[SessionId] =
    val rows = shown(listed, folder, pick)
    key match
      case PickKey.Toggle =>
        val other = pick.copy(all = !pick.all)
        val after = shown(listed, folder, other)
        val at    = rows.lift(pick.at).map(l => after.indexWhere(_.id == l.id)).filter(_ >= 0).getOrElse(0)
        PickNext.Stay(fitted(other.copy(at = at, top = 0), after.size, window))
      case _ => stepOver(pick, key, rows.map(_.id), window)

  /** The step of `key` from `pick` over the shown items `rows`, for a window of `window` rows: the keys that each
    * picker has. A move stops at the first and the last item. A typed text and Backspace change the search, and select
    * the first item. Enter gives the selected item, and does nothing with no item. Ctrl+A changes nothing here.
    */
  def stepOver[A](pick: Pick, key: PickKey, rows: Vector[A], window: Int): PickNext[A] =
    def moved(at      : Int): PickNext[A]    = PickNext.Stay(fitted(pick.copy(at = at), rows.size, window))
    def searched(query: String): PickNext[A] = PickNext.Stay(Pick(query, pick.all))
    key match
      case PickKey.Up        => moved(pick.at - 1)
      case PickKey.Down      => moved(pick.at + 1)
      case PickKey.PageUp    => moved(pick.at - window.max(1))
      case PickKey.PageDown  => moved(pick.at + window.max(1))
      case PickKey.Enter     => rows.lift(pick.at).fold[PickNext[A]](PickNext.Stay(pick))(PickNext.Open(_))
      case PickKey.Escape    => PickNext.Cancel
      case PickKey.Backspace =>
        val query = pick.query
        if query.isEmpty then PickNext.Stay(pick)
        else searched(query.substring(0, query.offsetByCodePoints(query.length, -1)))
      case PickKey.Typed(text) =>
        // A control character is not text, so it changes no search.
        val typed = text.filterNot(_.isControl)
        if typed.isEmpty then PickNext.Stay(pick) else searched(pick.query + typed)
      case PickKey.Toggle => PickNext.Stay(pick)

  /** `pick` with the selection among `n` sessions, and with a window of `window` rows that holds the selection. The
    * window moves only as much as the selection needs.
    */
  def fitted(pick: Pick, n: Int, window: Int): Pick =
    val rows = window.max(1)
    val at   = pick.at.min(n - 1).max(0)
    val top  =
      if at < pick.top then at
      else if at >= pick.top + rows then at - rows + 1
      else pick.top
    pick.copy(at = at, top = top.min((n - rows).max(0)).max(0))

  /** The rows of the screen of the picker: a head with the scope and the place of the selection, the search, the
    * sessions of the window, and the keys. Each row has fewer columns than `width`, so no row wraps. `place` is the
    * folder for the person. With `all`, each session also shows its folder.
    */
  def rowsOf(
      listed: Vector[Listed],
      folder: String,
      place : String,
      pick  : Pick,
      width : Int,
      window: Int,
      g     : Glyphs
  ): Vector[Row] =
    val rows  = shown(listed, folder, pick)
    val now   = fitted(pick, rows.size, window)
    val dot   = s" ${g.dot} "
    val where = if pick.all then "each folder" else visible(place)
    val which = if rows.isEmpty then "none" else s"${now.at + 1} of ${rows.size}"
    val head  = Row(Vector(Span("Open a session", Tone.Accent), Span(s"$dot$where$dot$which", Tone.Dim)))
    val find  = Row(Vector(Span("Search: ", Tone.Dim), Span(visible(pick.query), Tone.Plain)))
    val body  =
      if rows.isEmpty then
        Vector(Row.of(if pick.query.trim.nonEmpty then "No session matches the search." else "No session.", Tone.Dim))
      else
        val shortWidth = rows.map(_.short.length).max
        val agoWidth   = rows.map(_.ago.length).max
        rows.slice(now.top, now.top + window.max(1)).zipWithIndex.map { (l, i) =>
          val selected = now.top + i == now.at
          val mark     = if selected then Span(s"${g.prompt} ", Tone.Accent) else Span("  ", Tone.Plain)
          val message  =
            if l.message.isEmpty then Span("(no message)", Tone.Dim)
            else Span(l.message, if selected then Tone.Accent else Tone.Plain)
          val parts = Vector(
            mark,
            Span(l.short.padTo(shortWidth, ' '), Tone.Dim),
            Span("  ", Tone.Plain),
            Span(l.ago.padTo(agoWidth, ' '), Tone.Dim),
            Span("  ", Tone.Plain)
          ) ++ l.status.map(status => Span(s"$status$dot", Tone.Warn)) ++
            l.loop.map(loop => Span(s"goal loop $loop$dot", Tone.Warn)) ++ Vector(message) ++
            Option.when(l.made > 0)(Span(s" (${SessionList.madeText(l.made)})", Tone.Dim)) ++
            Option.when(pick.all)(Span(s"$dot${l.place}", Tone.Dim))
          Row(parts)
        }
    val arrows = if g == Glyphs.ascii then "Up/Down" else "↑↓"
    val other  = if pick.all then "this folder" else "each folder"
    val keys   = Row.of(
      Vector(s"$arrows move", "Enter opens", "type to search", s"Ctrl+A $other", "Esc ends").mkString(dot),
      Tone.Dim
    )
    ((head +: find +: body) :+ keys).map(fit(_, width - 1, g))

  /** `row` with at most `most` columns: a longer row ends with the glyph `more`. */
  private[cli] def fit(row: Row, most: Int, g: Glyphs): Row =
    if MarkdownRows.columns(row.plain) <= most then row
    else if most < MarkdownRows.columns(g.more) then Row(Vector.empty)
    else
      val room  = most - MarkdownRows.columns(g.more)
      val spans = row.spans.foldLeft((Vector.empty[Span], room)) { case ((done, left), span) =>
        val taken = takeColumns(span.text, left)
        (done :+ span.copy(text = taken), left - MarkdownRows.columns(taken))
      }._1
      Row((spans :+ Span(g.more, Tone.Dim)).filter(_.text.nonEmpty))

  /** The longest start of `text` with at most `most` columns. A wide character that does not fit stays out. */
  private def takeColumns(text: String, most: Int): String =
    val points = text.codePoints().toArray.toVector.map(cp => String(Character.toChars(cp)))
    val fits   = points.map(MarkdownRows.columns).scanLeft(0)(_ + _).drop(1).takeWhile(_ <= most).size
    points.take(fits).mkString

  // ── The terminal ──

  /** The error of `--resume` with no terminal, for example with a pipe. */
  val NoTerminal: String = "--resume needs a terminal. --list lists the sessions, and --session ID opens one."

  /** Runs the picker on the terminal of this process, and gives the session to open, or none after Esc, Ctrl-C or the
    * end of the input. With no terminal it gives `NoTerminal`. `place` is the folder of the client for the person,
    * `all` starts with each folder (`--all`), and `color` false gives no color (`NO_COLOR`). At its end, the picker
    * removes its rows and gives the terminal its modes back.
    */
  def run(listed: Vector[Listed], folder: String, place: String, all: Boolean, color: Boolean)
      : Either[String, Option[SessionId]] =
    // As the console of the client (`EditorConsole.system`): with software signals, JLine 4 raises INT and also passes
    // on the key of a Ctrl-C.
    if System.getProperty(TerminalBuilder.PROP_SOFTWARE_SIGNALS) == null then
      System.setProperty(TerminalBuilder.PROP_SOFTWARE_SIGNALS, "false"): Unit
    val built = Option(System.console()).flatMap(_ =>
      Try(TerminalBuilder.builder().name("dspy4s-harness").system(true).dumb(true).encoding(UTF_8).build()).toOption
    )
    built match
      case Some(terminal) if terminal.getType != Terminal.TYPE_DUMB && terminal.getType != Terminal.TYPE_DUMB_COLOR =>
        try Right(
            session(
              terminal,
              color,
              _ => if all then Pick(all = true) else start(listed, folder),
              (pick, key, window) => step(pick, key, listed, folder, window),
              (pick, width, window, glyphs) => rowsOf(listed, folder, place, pick, width, window, glyphs)
            )
          )
        finally terminal.close()
      case other =>
        other.foreach(_.close())
        Left(NoTerminal)

  /** The keys of the picker on a terminal. `Type` is a key that types, and `Ignore` each key with no binding. */
  private enum Bound derives CanEqual:
    case Up, Down, PageUp, PageDown, Enter, Escape, Backspace, Toggle, Cancel, Type, Ignore

  /** Runs a picker on `terminal` until it gives an item, and gives the item, or none after Esc, Ctrl-C or the end of
    * the input. `initial` gives the first state for a window of N rows, `step` the next state of a key, and `rowsOf`
    * the rows for a state, a width and a window. The second row is the search, and the cursor stays at its end. At its
    * end, the picker removes its rows, and gives the terminal its modes and its resize handler back. `color` false
    * gives no color.
    */
  private[cli] def session[A](
      terminal: Terminal,
      color   : Boolean,
      initial : Int => Pick,
      step    : (Pick, PickKey, Int) => PickNext[A],
      rowsOf  : (Pick, Int, Int, Glyphs) => Vector[Row]
  ): Option[A] =
    val glyphs = if UTF_8.equals(terminal.encoding()) then Glyphs.unicode else Glyphs.ascii
    val saved  = terminal.enterRawMode()
    // Ctrl-C is a key of the picker, not a signal.
    val raw = terminal.getAttributes
    raw.setLocalFlag(Attributes.LocalFlag.ISIG, false)
    terminal.setAttributes(raw)
    val display     = Display(terminal, false)
    val lock        = Object()
    def window: Int = (terminal.getSize.getRows - 5).min(15).max(3)
    val state       = AtomicReference(initial(window))
    // A resize draws again on the thread of the signal, so the lock keeps one draw at a time.
    def draw(): Unit =
      lock.synchronized {
        val size  = terminal.getSize
        val width = if size.getColumns > 0 then size.getColumns else 80
        display.resize(Size.of(width, size.getRows.max(1)))
        val rows = rowsOf(state.get, width, window, glyphs)
        // The cursor stays at the end of the search, the second row.
        display.update(rows.map(attributed(_, color)).asJava, size.cursorPos(1, MarkdownRows.columns(rows(1).plain)))
        terminal.flush()
      }
    val resized = terminal.handle(Terminal.Signal.WINCH, _ => draw())
    val keys    = keyMap(terminal)
    val reader  = BindingReader(terminal.reader())
    @tailrec
    def readKeys(): Option[A] =
      Option(reader.readBinding(keys)) match
        // The end of the input ends the picker.
        case None               => None
        case Some(Bound.Ignore) => readKeys()
        case Some(bound)        =>
          val key = bound match
            case Bound.Up        => PickKey.Up
            case Bound.Down      => PickKey.Down
            case Bound.PageUp    => PickKey.PageUp
            case Bound.PageDown  => PickKey.PageDown
            case Bound.Enter     => PickKey.Enter
            case Bound.Backspace => PickKey.Backspace
            case Bound.Toggle    => PickKey.Toggle
            case Bound.Type      => PickKey.Typed(reader.getLastBinding)
            case _               => PickKey.Escape
          step(state.get, key, window) match
            case PickNext.Stay(pick) =>
              state.set(pick)
              draw()
              readKeys()
            case PickNext.Open(item) => Some(item)
            case PickNext.Cancel     => None
    try
      draw()
      readKeys()
    finally
      lock.synchronized {
        Try(display.update(java.util.List.of(), 0)): Unit
        terminal.flush()
      }
      terminal.handle(Terminal.Signal.WINCH, resized): Unit
      terminal.setAttributes(saved)

  /** The bindings of the keys: the arrows and the pages in both modes of the keypad, Ctrl-P and Ctrl-N, Enter, Esc,
    * Backspace, Ctrl+A, Ctrl-C and Ctrl-D, and each key that types.
    */
  private def keyMap(terminal: Terminal): KeyMap[Bound] =
    val keys                                       = KeyMap[Bound]()
    def of(capability: Capability): Vector[String] =
      Try(Option(KeyMap.key(terminal, capability))).toOption.flatten.filter(_.nonEmpty).toVector
    def bind(bound: Bound, sequences: Vector[String]): Unit = keys.bind(bound, sequences.distinct.asJava)
    bind(Bound.Type, (32 to 126).map(_.toChar.toString).toVector)
    keys.setUnicode(Bound.Type)
    keys.setNomatch(Bound.Ignore)
    bind(Bound.Up, Vector("\u001b[A", "\u001bOA", KeyMap.ctrl('P')) ++ of(Capability.key_up))
    bind(Bound.Down, Vector("\u001b[B", "\u001bOB", KeyMap.ctrl('N')) ++ of(Capability.key_down))
    bind(Bound.PageUp, Vector("\u001b[5~") ++ of(Capability.key_ppage))
    bind(Bound.PageDown, Vector("\u001b[6~") ++ of(Capability.key_npage))
    bind(Bound.Enter, Vector("\r", "\n"))
    bind(Bound.Escape, Vector(KeyMap.esc()))
    bind(Bound.Backspace, Vector(KeyMap.del(), KeyMap.ctrl('H')))
    bind(Bound.Toggle, Vector(KeyMap.ctrl('A')))
    bind(Bound.Cancel, Vector(KeyMap.ctrl('C'), KeyMap.ctrl('D')))
    // A short wait tells Esc from the start of the sequence of an arrow.
    keys.setAmbiguousTimeout(150L)
    keys

  private def attributed(row: Row, color: Boolean): AttributedString =
    val builder = AttributedStringBuilder()
    row.spans.foreach(span => builder.styled(EditorConsole.styleOf(span, color), span.text))
    builder.toAttributedString
