package dspy4s.harness.inspect

import org.commonmark.Extension
import org.commonmark.ext.gfm.strikethrough.{Strikethrough, StrikethroughExtension}
import org.commonmark.ext.gfm.tables.{TableBlock, TableBody, TableCell, TableHead, TablesExtension}
import org.commonmark.node.{BlockQuote, BulletList, Code, Emphasis, FencedCodeBlock, HardLineBreak, Heading, HtmlBlock}
import org.commonmark.node.{HtmlInline, Image, IndentedCodeBlock, Link, LinkReferenceDefinition, ListBlock, Node}
import org.commonmark.node.{OrderedList, Paragraph, SoftLineBreak, StrongEmphasis, Text, ThematicBreak}
import org.commonmark.parser.Parser

import scala.annotation.tailrec

import Html.escape

/** The Markdown of the messages and the replies of the chat view as HTML (docs/code-harness/OBSERVABILITY.md, 5.7). The
  * model writes its replies in Markdown, and a raw view showed each mark, for example ```` ``` ```` and `**`.
  *
  *   - The parser is commonmark-java with GFM tables and strikethrough, as in the client (CLI_SCREEN.md, 15). So the
  *     client and the inspector read a reply in the same way. Each text is a valid document, and a fence with no end is
  *     a code block to the end of the text. A `~` alone does not strike a text.
  *   - A fence of Scala has the colors of `Highlight.source`. A line end in a paragraph stays a line end, as in a chat.
  *     A bare URL is a link. An image is a link to the image with its text, so the page loads nothing from a URL of the
  *     model.
  *
  * The rules of safety:
  *   - Each text of the tree goes through `clean` and `Html.escape`, so a text makes no markup. The renderer makes only
  *     the tags of `Tags`, and each of them is closed. Raw HTML shows as text.
  *   - The parser decodes a character reference, so `&#27;` gives an ESC in the tree. `clean` removes each control
  *     character apart from a line end and a tab, and it shows a mark of the direction of the text as an escape such as
  *     `‮`. So a text cannot show in an order that is not the order of its source.
  *   - Only a link to `https:`, `http:` or `mailto:` gets an `href`. Each other link, for example a relative path of
  *     the repository or `javascript:`, shows its text, with the target in its `title`.
  */
object Markdown:

  /** The tags that the renderer makes. `br` and `hr` have no end tag. */
  val Tags: Set[String] = Set(
    "p",
    "br",
    "code",
    "strong",
    "em",
    "del",
    "ul",
    "ol",
    "li",
    "blockquote",
    "h3",
    "h4",
    "h5",
    "hr",
    "pre",
    "table",
    "thead",
    "tbody",
    "tr",
    "th",
    "td",
    "div",
    "span",
    "button",
    "a"
  )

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

  /** The HTML of `text`. A text whose document gives no HTML, for example a text of only link definitions, shows its
    * source.
    */
  def html(text: String): String =
    val shown = blocks(children(parser.parse(text)), Place.Block)
    if shown.isEmpty && !text.isBlank then source(text) else shown

  /** The HTML of `line` for a row of a view (L31): its inline parts, as in a paragraph, with no block. A heading mark
    * at its start goes away, and a line end is a space. A line that starts another block, for example a list item or a
    * quote, shows its mark as text.
    */
  def inline(line: String): String =
    val one = HeadingMark.replaceFirstIn(line.replace("\r", "").replace('\n', ' '), "").trim
    lineHtml(one).orElse(lineHtml(guard(one))).getOrElse(plain(one))

  /** The mark of a heading at the start of a line, with its spaces. */
  private val HeadingMark = """^ {0,3}#{1,6}\s+""".r

  /** The number of an item of an ordered list at the start of a line. */
  private val Number = """^\d{1,9}(?=[.)])""".r

  /** The inline HTML of `line` when its document is one paragraph or nothing. */
  private def lineHtml(line: String): Option[String] =
    children(parser.parse(line)) match
      case Vector()             => Some("")
      case Vector(p: Paragraph) => Some(inlines(children(p), Place.Line))
      case _                    => None

  /** `line` with a backslash before the mark of its block, so the parser reads a paragraph: `\- item`, `1\. one`,
    * `\> quote`.
    */
  private def guard(line: String): String =
    Number.findPrefixOf(line) match
      case Some(number) => s"$number\\${line.drop(number.length)}"
      case None         => if line.isEmpty then line else s"\\$line"

  // ── The blocks ──

  /** Where an inline part is: in a block, in the label of a link, or in one line of `inline`. A link holds no other
    * link, and a line has no line end.
    */
  private enum Place derives CanEqual:
    case Block, Label, Line

  private def blocks(nodes: Vector[Node], at: Place): String = nodes.map(block(_, at)).mkString

  private def block(node: Node, at: Place): String =
    node match
      case p: Paragraph => s"<p>${inlines(children(p), at)}</p>"
      case h: Heading   =>
        val tag = h.getLevel match
          case 1 => "h3"
          case 2 => "h4"
          case _ => "h5"
        s"<$tag>${inlines(children(h), at)}</$tag>"
      case _: ThematicBreak  => "<hr>"
      case q: BlockQuote     => s"<blockquote>${blocks(children(q), at)}</blockquote>"
      case list: BulletList  => items(list, "<ul>", "</ul>")
      case list: OrderedList =>
        val start = Option(list.getMarkerStartNumber).fold(1)(_.intValue)
        items(list, if start == 1 then "<ol>" else s"""<ol start="$start">""", "</ol>")
      case c: FencedCodeBlock         => code(Option(c.getInfo).fold("")(_.trim.takeWhile(!_.isWhitespace)), c.getLiteral)
      case c: IndentedCodeBlock       => code("", c.getLiteral)
      case h: HtmlBlock               => source(h.getLiteral)
      case t: TableBlock              => table(t)
      case _: LinkReferenceDefinition => ""
      case other                      => blocks(children(other), at)

  /** The items of `list`. A paragraph in an item keeps its `p`, also in a tight list. */
  private def items(list: ListBlock, open: String, close: String): String =
    children(list).map(item => s"<li>${blocks(children(item), Place.Block)}</li>").mkString(open, "", close)

  /** The languages of a fence that get the colors of Scala (L26). */
  private val ScalaNames = Set("scala", "scala3", "sc")

  /** A code block with its language, a `Copy` button, and each line of its code. */
  private def code(info: String, literal: String): String =
    val lang  = clean(info)
    val text  = clean(literal.stripSuffix("\n"))
    val shown = if ScalaNames(lang.toLowerCase) then Highlight.sourceHtml(text) else escape(text)
    s"""<div class="md-code"><div class="md-code-head"><span>${escape(lang)}</span>""" +
      """<button data-copy-code>Copy</button></div>""" + s"<pre><code>$shown</code></pre></div>"

  /** `text` as a paragraph of plain text with its bare URLs: the source of an HTML block, or of a text with no HTML. */
  private def source(text: String): String =
    s"<p>${text.stripSuffix("\n").split("\n", -1).map(plain).mkString("<br>")}</p>"

  /** A table with the alignment of each column. */
  private def table(node: TableBlock): String =
    val parts                = children(node)
    val head                 = parts.collect { case h: TableHead => h }.flatMap(children)
    val body                 = parts.collect { case b: TableBody => b }.flatMap(children)
    def row(r: Node): String = children(r).collect { case c: TableCell => cell(c) }.mkString("<tr>", "", "</tr>")
    s"""<div class="md-table"><table><thead>${head.map(row).mkString}</thead><tbody>""" +
      body.map(row).mkString + "</tbody></table></div>"

  private def cell(c: TableCell): String =
    val tag   = if c.isHeader then "th" else "td"
    val align = Option(c.getAlignment).map(_.name) match
      case Some("RIGHT")  => " style=\"text-align:right\""
      case Some("CENTER") => " style=\"text-align:center\""
      case _              => ""
    s"<$tag$align>${inlines(children(c), Place.Block)}</$tag>"

  // ── The inline parts ──

  private def inlines(nodes: Vector[Node], at: Place): String = nodes.map(part(_, at)).mkString

  private def part(node: Node, at: Place): String =
    node match
      case t: Text                             => if at == Place.Label then escape(clean(t.getLiteral)) else plain(t.getLiteral)
      case c: Code                             => s"<code>${escape(clean(c.getLiteral))}</code>"
      case e: Emphasis                         => s"<em>${inlines(children(e), at)}</em>"
      case s: StrongEmphasis                   => s"<strong>${inlines(children(s), at)}</strong>"
      case s: Strikethrough                    => s"<del>${inlines(children(s), at)}</del>"
      case l: Link                             => link(l.getDestination, inlines(children(l), Place.Label), at)
      case i: Image                            => link(i.getDestination, inlines(children(i), Place.Label), at)
      case h: HtmlInline                       => escape(clean(h.getLiteral))
      case _: SoftLineBreak | _: HardLineBreak => if at == Place.Line then " " else "<br>"
      case other                               => inlines(children(other), at)

  /** A link to `target` with the HTML `label`. In the label of a link, only the label shows. */
  private def link(target: String, label: String, at: Place): String =
    if at == Place.Label then label else anchor(target, label)

  /** The HTML of a plain text with its bare URLs as links. */
  private def plain(text: String): String =
    val out                                  = StringBuilder()
    @tailrec def go(from: Int, i: Int): Unit =
      if i >= text.length then out ++= escape(clean(text.substring(from)))
      else
        bare(text, i) match
          case Some(url) =>
            out ++= escape(clean(text.substring(from, i)))
            out ++= anchor(url, escape(clean(url)))
            go(i + url.length, i + url.length)
          case None => go(from, i + 1)
    go(0, 0)
    out.result()

  /** The bare URL at `text(i)`, up to white space. Marks at its end, such as a period, stay out of the URL. */
  private def bare(text: String, i: Int): Option[String] =
    if text(i) != 'h' || !(text.startsWith("https://", i) || text.startsWith("http://", i)) ||
      text.lift(i - 1).exists(_.isLetterOrDigit)
    then None
    else
      val raw   = text.substring(i).takeWhile(c => !c.isWhitespace && !"<>\"'`".contains(c))
      val url   = raw.reverse.dropWhile(".,;:!?)]".contains(_)).reverse
      val fixed =
        if url.count(_ == '(') > url.count(_ == ')') && raw.drop(url.length).startsWith(")") then url + ")" else url
      Option.when(fixed.length > "https://".length)(fixed)

  /** True for a target that a page can open with no risk: `https:`, `http:` or `mailto:`, with no white space, no
    * control character and no format character, for example a mark of the direction of the text.
    */
  def safe(target: String): Boolean =
    val lower = target.toLowerCase(java.util.Locale.ROOT)
    (lower.startsWith("https://") || lower.startsWith("http://") || lower.startsWith("mailto:")) &&
    !target.exists(c => c.isWhitespace || c.isControl || Character.getType(c) == Character.FORMAT)

  /** A link to `target`. A link with no label shows its target. */
  private def anchor(target: String, label: String): String =
    val shown = if label.isEmpty then escape(clean(target)) else label
    if safe(target) then s"""<a href="${escape(target)}" rel="noopener noreferrer" target="_blank">$shown</a>"""
    else s"""<span class="md-link" title="${escape(clean(target))}">$shown</span>"""

  // ── The characters ──

  /** `text` with no control character apart from a line end and a tab, and with an escape such as `‮` for each mark of
    * the direction of the text, as `printable` of the client.
    */
  private def clean(text: String): String =
    text.flatMap {
      case c @ ('\n' | '\t')              => c.toString
      case c if Character.isISOControl(c) => ""
      case c if direction(c)              => f"\\u${c.toInt}%04x"
      case c                              => c.toString
    }

  /** True for a mark of the direction of the text. */
  private def direction(c: Char): Boolean =
    c == '؜' || c == '‎' || c == '‏' ||
      (c >= '‪' && c <= '‮') ||
      (c >= '⁦' && c <= '⁩')

  // ── The tree ──

  private def children(node: Node): Vector[Node] =
    Vector.unfold(Option(node.getFirstChild))(_.map(child => (child, Option(child.getNext))))
