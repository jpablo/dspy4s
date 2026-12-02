package dspy4s.harness.cli

import org.commonmark.Extension
import org.commonmark.ext.gfm.strikethrough.{Strikethrough, StrikethroughExtension}
import org.commonmark.ext.gfm.tables.{TableBlock, TableBody, TableCell, TableHead, TablesExtension}
import org.commonmark.node.{BlockQuote, BulletList, Code, Emphasis, FencedCodeBlock, HardLineBreak, Heading, HtmlBlock}
import org.commonmark.node.{HtmlInline, Image, IndentedCodeBlock, Link, LinkReferenceDefinition, ListBlock, Node}
import org.commonmark.node.{OrderedList, Paragraph, SoftLineBreak, StrongEmphasis, Text, ThematicBreak}
import org.commonmark.parser.Parser
import org.jline.utils.WCWidth

import java.util.concurrent.atomic.AtomicReference

/** The rows of the Markdown that the model writes, for the line editor (CLI_SCREEN.md, 15).
  *
  *   - The parser is commonmark-java with GFM tables and strikethrough. Each text is a valid document, so `of` never
  *     fails. A fence with no end is a code block to the end of the text.
  *   - The marks of Markdown go, and the spans get the tones and the marks of their styles. A line end in a paragraph
  *     stays a line end.
  *   - No row is wider than `width` columns, apart from a line of a code block. A word wider than the width breaks at
  *     the width. A block gets at least `MinWidth` columns, also deep in lists and quotes.
  *   - The parser decodes a character reference, so `&#27;` gives an ESC in the tree. Each text of the tree goes
  *     through `printable`, and each URL through `visible`, when it becomes a span. So a span holds no control
  *     character, and only the console writes escape codes.
  */
object MarkdownRows:

  /** The least width of a block, in columns. A narrower block gets this width, and the terminal wraps its rows. */
  private val MinWidth = 10

  /** The most rule glyphs of a thematic break. */
  private val RuleWidth = 40

  /** The parser. A `~` alone does not strike a text, because a model writes `~10` for "about 10". A parser is safe on
    * many threads.
    */
  private val parser: Parser = Parser.builder()
    .extensions(
      java.util.List.of[Extension](
        TablesExtension.create(),
        StrikethroughExtension.builder().requireTwoTildes(true).build()
      )
    )
    .build()

  /** The last text of `of`, with its width, its glyphs and its rows. The live block renders the draft at each frame,
    * and the text of a draft stays the same while the model writes the code of its step.
    */
  private val last = AtomicReference[Option[(String, Int, Glyphs, Vector[Row])]](None)

  /** The rows of `text` as Markdown, at most `width` columns wide, with the glyphs `glyphs`. A text whose document
    * gives no row, for example a text of only link definitions, shows its source.
    */
  def of(text: String, width: Int, glyphs: Glyphs): Vector[Row] =
    last.get match
      case Some((known, w, g, rows)) if known == text && w == width && g == glyphs => rows
      case _                                                                       =>
        val rows = render(text, width, glyphs)
        last.set(Some((text, width, glyphs, rows)))
        rows

  private def render(text: String, width: Int, glyphs: Glyphs): Vector[Row] =
    val room  = width.max(MinWidth)
    val rows  = blocks(children(parser.parse(text)), room, glyphs, tight = false)
    val shown = if rows.isEmpty && !text.isBlank then source(text, room) else rows
    shown.map(row => Row(compact(row.spans)))

  /** `spans` with no empty span, and with each two spans of the same tone and marks next to each other as one. */
  private[cli] def compact(spans: Vector[Span]): Vector[Span] =
    spans.filter(_.text.nonEmpty).foldLeft(Vector.empty[Span]) { (done, span) =>
      done.lastOption match
        case Some(last) if last.tone == span.tone && last.marks.equals(span.marks) =>
          done.init :+ last.copy(text = last.text + span.text)
        case _ => done :+ span
    }

  /** The columns of `text` in a terminal: a wide character counts 2, and a mark that combines counts 0. */
  private[cli] def columns(text: String): Int = text.codePoints().map(columnsOf).sum()

  private def columnsOf(cp: Int): Int = WCWidth.wcwidth(cp).max(0)

  private def spanColumns(spans: Vector[Span]): Int = spans.map(span => columns(span.text)).sum

  // ── The blocks ──

  private val Blank = Row(Vector.empty)

  /** The rows of the blocks `nodes`, with a blank row between two blocks, or with none in a tight list. */
  private def blocks(nodes: Vector[Node], width: Int, g: Glyphs, tight: Boolean): Vector[Row] =
    join(nodes.map(block(_, width, g)).filter(_.nonEmpty), tight)

  private def join(parts: Vector[Vector[Row]], tight: Boolean): Vector[Row] =
    parts.reduceOption((above, below) => if tight then above ++ below else (above :+ Blank) ++ below)
      .getOrElse(Vector.empty)

  private def block(node: Node, width: Int, g: Glyphs): Vector[Row] =
    node match
      case p: Paragraph  => lines(inlines(children(p), Style.Plain)).flatMap(wrap(_, width))
      case h: Heading    => lines(inlines(children(h), Style.Plain.and(Mark.Bold))).flatMap(wrap(_, width))
      case q: BlockQuote =>
        val bar = Vector(Span(s"${g.bar} ", Tone.Dim))
        prefixed(blocks(children(q), inner(width, 2), g, tight = false), bar, bar, Vector(Span(g.bar, Tone.Dim)))
      case list: BulletList  => items(list, _ => s"${g.bullet} ", width, g)
      case list: OrderedList =>
        val start     = Option(list.getMarkerStartNumber).fold(1)(_.intValue)
        val delimiter = Option(list.getMarkerDelimiter).getOrElse(".")
        items(list, i => s"${start + i}$delimiter ", width, g)
      case c: FencedCodeBlock         => code(c.getLiteral, g)
      case c: IndentedCodeBlock       => code(c.getLiteral, g)
      case h: HtmlBlock               => source(h.getLiteral, width)
      case _: ThematicBreak           => Vector(Row(Vector(Span(g.rule * width.min(RuleWidth), Tone.Dim))))
      case t: TableBlock              => table(t, width, g)
      case _: LinkReferenceDefinition => Vector.empty
      case other                      => blocks(children(other), width, g, tight = false)

  /** The width of a block after a prefix of `used` columns. */
  private def inner(width: Int, used: Int): Int = (width - used).max(MinWidth)

  /** The items of `list`: the marker of the item `i` before its first row, and spaces of the same width before each
    * other row. A blank row in an item stays blank.
    */
  private def items(list: ListBlock, marker: Int => String, width: Int, g: Glyphs): Vector[Row] =
    val all = children(list).zipWithIndex.map { (item, i) =>
      val mark    = marker(i)
      val content = blocks(children(item), inner(width, columns(mark)), g, list.isTight)
      prefixed(
        if content.isEmpty then Vector(Blank) else content,
        Vector(Span(mark, Tone.Plain)),
        Vector(Span(" " * columns(mark), Tone.Plain)),
        Vector.empty
      )
    }
    join(all, list.isTight)

  /** `rows` with `first` before the first row, `rest` before each other row, and `blank` as each blank row. */
  private def prefixed(rows: Vector[Row], first: Vector[Span], rest: Vector[Span], blank: Vector[Span]): Vector[Row] =
    rows.zipWithIndex.map { (row, i) =>
      if i == 0 then Row(first ++ row.spans)
      else if row.spans.forall(_.text.isEmpty) then Row(blank)
      else Row(rest ++ row.spans)
    }

  /** The lines of a code block, each line in full after a dim bar, as the code of a cell. */
  private def code(literal: String, g: Glyphs): Vector[Row] =
    linesOf(literal).map(line => Row(Vector(Span(s"${g.bar} ", Tone.Dim), Span(clean(line), Tone.Plain))))

  /** The lines of `text` as plain text, wrapped: the source of an HTML block, or of a text with no rows. */
  private def source(text: String, width: Int): Vector[Row] =
    linesOf(text).flatMap(line => wrap(Vector(Span(clean(line), Tone.Plain)), width))

  private def linesOf(text: String): Vector[String] = text.stripSuffix("\n").split("\n", -1).toVector

  // ── The tables ──

  private enum Align derives CanEqual:
    case Left, Center, Right

  private final case class Cell(spans: Vector[Span], align: Align)

  /** The rows of a table. When the columns fit the width, each row shows its cells in line, with `│` between them, the
    * rule of `┼` under the header, and the alignment of each column. Else each row shows its cells with ` │ ` between
    * them on one line, which wraps. The header is bold.
    */
  private def table(node: TableBlock, width: Int, g: Glyphs): Vector[Row] =
    val parts                                             = children(node)
    val heads                                             = parts.collect { case h: TableHead => h }.flatMap(children).map(cellsOf)
    val bodies                                            = parts.collect { case b: TableBody => b }.flatMap(children).map(cellsOf)
    val all                                               = heads ++ bodies
    val count                                             = all.map(_.size).maxOption.getOrElse(0)
    val widths                                            = (0 until count).toVector.map(j => all.map(_.lift(j).fold(0)(c => spanColumns(c.spans))).max)
    val sep                                               = Span(s" ${g.bar} ", Tone.Dim)
    def joined(cells: Vector[Vector[Span]]): Vector[Span] =
      cells.reduceOption((left, right) => (left :+ sep) ++ right).getOrElse(Vector.empty)
    if widths.sum + 3 * (count - 1).max(0) <= width then
      def line(cells: Vector[Cell]): Row =
        Row(joined(widths.zipWithIndex.map { (w, j) =>
          val cell        = cells.lift(j).getOrElse(Cell(Vector.empty, Align.Left))
          val room        = w - spanColumns(cell.spans)
          val (left, end) = cell.align match
            case Align.Left   => (0, room)
            case Align.Right  => (room, 0)
            case Align.Center => (room / 2, room - room / 2)
          // The last cell gets no spaces at its end.
          val right = if j == count - 1 then 0 else end
          (Span(" " * left, Tone.Plain) +: cell.spans) :+ Span(" " * right, Tone.Plain)
        }))
      val rule = Row(Vector(Span(widths.map(g.rule * _).mkString(s"${g.rule}${g.cross}${g.rule}"), Tone.Dim)))
      heads.map(line) ++ Option.when(heads.nonEmpty)(rule).toVector ++ bodies.map(line)
    else all.flatMap(cells => wrap(joined(cells.map(_.spans)), width))

  private def cellsOf(row: Node): Vector[Cell] =
    children(row).collect { case cell: TableCell =>
      val style = if cell.isHeader then Style.Plain.and(Mark.Bold) else Style.Plain
      val spans = inlines(children(cell), style).map {
        case Bit.Piece(span) => span
        case Bit.End         => Span(" ", style.tone, style.marks)
      }
      val align = Option(cell.getAlignment).map(_.name) match
        case Some("RIGHT")  => Align.Right
        case Some("CENTER") => Align.Center
        case _              => Align.Left
      Cell(spans, align)
    }

  // ── The inline parts ──

  /** The tone and the marks of a text. */
  private final case class Style(tone: Tone, marks: Set[Mark]):
    def and(mark: Mark): Style = copy(marks = marks + mark)

  private object Style:
    val Plain: Style = Style(Tone.Plain, Set.empty)

  /** A part of the inline text of a block: a span, or the end of a line. */
  private enum Bit derives CanEqual:
    case Piece(span: Span)
    case End

  private def inlines(nodes: Vector[Node], style: Style): Vector[Bit] = nodes.flatMap(part(_, style))

  private def part(node: Node, style: Style): Vector[Bit] =
    node match
      case t: Text           => Vector(piece(t.getLiteral, style))
      case c: Code           => Vector(piece(c.getLiteral, style.copy(tone = Tone.Code)))
      case e: Emphasis       => inlines(children(e), style.and(Mark.Italic))
      case s: StrongEmphasis => inlines(children(s), style.and(Mark.Bold))
      case s: Strikethrough  => inlines(children(s), style.and(Mark.Strike))
      case l: Link           =>
        val label = inlines(children(l), style.and(Mark.Underline))
        label ++ target(l.getDestination, plainOf(label))
      case i: Image                            => piece(s"[${plainOf(inlines(children(i), style))}]", style) +: target(i.getDestination, "")
      case h: HtmlInline                       => Vector(piece(h.getLiteral, style))
      case _: SoftLineBreak | _: HardLineBreak => Vector(Bit.End)
      case other                               => inlines(children(other), style)

  /** The URL of a link after its text, in the dim tone, when the URL is not the same as the text. */
  private def target(url: String, label: String): Vector[Bit] =
    if url.isEmpty || url == label || url.stripPrefix("mailto:") == label then Vector.empty
    else Vector(Bit.Piece(Span(s" (${visible(url)})", Tone.Dim)))

  /** A span of `text` in `style`, with no control character and no line end. */
  private def piece(text: String, style: Style): Bit = Bit.Piece(Span(clean(text), style.tone, style.marks))

  private def clean(text: String): String = printable(text).replace('\n', ' ')

  private def plainOf(bits: Vector[Bit]): String =
    bits.map {
      case Bit.Piece(span) => span.text
      case Bit.End         => " "
    }.mkString

  /** The lines of `bits`: a new line at each end of a line. */
  private def lines(bits: Vector[Bit]): Vector[Vector[Span]] =
    bits.foldLeft(Vector(Vector.empty[Span])) {
      case (done, Bit.End)         => done :+ Vector.empty
      case (done, Bit.Piece(span)) => done.init :+ (done.last :+ span)
    }

  // ── The wrap ──

  /** A word of a line: the spaces before it, and its spans with no space. */
  private final case class Word(gap: Vector[Span], body: Vector[Span])

  private val Runs = " +|[^ ]+".r

  private def words(line: Vector[Span]): Vector[Word] =
    val runs              = line.flatMap(span => Runs.findAllIn(span.text).map(run => span.copy(text = run)))
    val (done, gap, body) = runs.foldLeft((Vector.empty[Word], Vector.empty[Span], Vector.empty[Span])) {
      case ((found, spaces, letters), run) =>
        if run.text.startsWith(" ") then
          if letters.isEmpty then (found, spaces :+ run, letters)
          else (found :+ Word(spaces, letters), Vector(run), Vector.empty)
        else (found, spaces, letters :+ run)
    }
    if body.isEmpty then done else done :+ Word(gap, body)

  /** The rows of `line` at most `width` columns wide. A word goes on the row when it fits, else on a new row. The
    * spaces before the first word of a row go. A word wider than the width breaks at the width.
    */
  private def wrap(line: Vector[Span], width: Int): Vector[Row] =
    final case class Fill(rows: Vector[Row], current: Vector[Span], used: Int)
    val filled = words(line).foldLeft(Fill(Vector.empty, Vector.empty, 0)) { (fill, word) =>
      val size = spanColumns(word.body)
      val gap  = spanColumns(word.gap)
      if fill.current.nonEmpty && fill.used + gap + size <= width then
        Fill(fill.rows, fill.current ++ word.gap ++ word.body, fill.used + gap + size)
      else
        val rows   = if fill.current.nonEmpty then fill.rows :+ Row(fill.current) else fill.rows
        val pieces = split(word.body, width)
        Fill(rows ++ pieces.init.map(Row(_)), pieces.last, spanColumns(pieces.last))
    }
    if filled.current.nonEmpty || filled.rows.isEmpty then filled.rows :+ Row(filled.current) else filled.rows

  /** The pieces of a word, each at most `width` columns wide. A character that does not fit starts the next piece. */
  private def split(body: Vector[Span], width: Int): Vector[Vector[Span]] =
    if spanColumns(body) <= width then Vector(body)
    else
      var pieces = Vector.empty[Vector[Span]]
      var piece  = Vector.empty[Span]
      var used   = 0
      body.foreach { span =>
        val text  = span.text
        var start = 0
        var i     = 0
        while i < text.length do
          val cp = text.codePointAt(i)
          val w  = columnsOf(cp)
          if used + w > width && used > 0 then
            if i > start then piece = piece :+ span.copy(text = text.substring(start, i))
            pieces = pieces :+ piece
            piece = Vector.empty
            used = 0
            start = i
          used += w
          i += Character.charCount(cp)
        if i > start then piece = piece :+ span.copy(text = text.substring(start, i))
      }
      pieces :+ piece

  // ── The tree ──

  private def children(node: Node): Vector[Node] =
    Vector.unfold(Option(node.getFirstChild))(_.map(child => (child, Option(child.getNext))))
