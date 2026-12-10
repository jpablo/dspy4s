package dspy4s.harness

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Locale

/** The manual of the harness that a cell reads with `manual(topic)` (the request of 2026-12-02): the pages of
  * site/docs/harness, which the build puts in the resources under `harness-manual`, with the files of the cells that
  * they include. The task of a session of the person holds a short core of the manual (`Manual` of harness-host), and
  * the model reads a page or a part of a page when the person asks more.
  *
  * A topic is one of these:
  *   - the empty text: the list of the pages and their parts;
  *   - the name of a page, as `memory`: the start of the page, before its first part, and the list of its parts;
  *   - a page and the title of one of its parts, as `sessions/Scopes`: that part, up to the next title of the same
  *     level. The case of the title does not matter.
  *
  * The model sees at most `HarnessLimits.maxObservation` characters of the output of a cell. So a text that is longer
  * than `pieceChars` of that limit comes in pieces, with a note at the end of each one, and `topic#n` gives the piece
  *   n. In a live check of 2026-12-02, `manual("memory")` gave all of the page, and the model saw only its first 4,000
  *      characters. The default limit is 16,000 characters since 2026-12-08, so most parts come in one piece. The size
  *      of a piece comes from the limit of the session (the review of 2026-12-09, finding 13): before, it came from the
  *      default limits, so a session with a limit of 4,000 characters got pieces of 15,600 characters, and the preview
  *      hid their middle.
  *
  * The pages use the snippets of mkdocs: a line `--8<-- "path:name"` includes the part `name` of a file of cells, the
  * lines between `// --8<-- [start:name]` and `// --8<-- [end:name]`. HarnessManual puts those lines in place of the
  * line of the include, with the indent of that line, so the model reads the cell itself.
  */
object HarnessManual:

  /** A page: its name (the name of its file with no `.md`), its title (its first heading) and its text. */
  final case class Page(name: String, title: String, text: String) derives CanEqual

  /** The names of the pages, in the order of the list of the pages of index.md. */
  val Names: Vector[String] = Vector(
    "index",
    "first-run",
    "terminal-client",
    "providers",
    "guest-api",
    "sandbox",
    "sessions",
    "memory",
    "inspector"
  )

  /** The room in the output of a cell for the notes that the host adds after a piece. */
  val NotesRoom: Int = 400

  /** The fewest characters of a piece. A smaller piece leaves too little room for text next to the note of the piece.
    * So with a limit of a cell output below 900 characters (`MinPieceChars` and `NotesRoom`), the preview cuts a piece,
    * and the note of the preview shows the cut.
    */
  val MinPieceChars: Int = 500

  /** The most characters of one answer, with its note, for a session whose cell output has at most `maxObservation`
    * characters: that limit less `NotesRoom`, and at least `MinPieceChars`.
    */
  def pieceChars(maxObservation: Int): Int = (maxObservation - NotesRoom).max(MinPieceChars)

  /** The pages of the resources, with each include resolved. A page that is not in the resources is not in the list. */
  lazy val pages: Vector[Page] = Names.flatMap { name =>
    resource(s"$name.md").map { raw =>
      val text  = resolve(raw, file => resource(s"doc-cells/$file"))
      val title = text.linesIterator.find(_.startsWith("# ")).fold(name)(_.stripPrefix("# ").trim)
      Page(name, title, text)
    }
  }

  /** The text of `topic`, or of its piece `topic#n`, or an error that names the topics. A piece has at most
    * `pieceChars` characters, with its note (`HarnessManual.pieceChars` of the limit of the session).
    */
  def read(topic: String, pieceChars: Int): Either[String, String] =
    val trimmed       = topic.trim
    val (base, piece) = trimmed.lastIndexOf('#') match
      case -1 => (trimmed, Some(1))
      case at => (trimmed.take(at).trim, trimmed.drop(at + 1).trim.toIntOption)
    for
      n     <- piece.toRight(s"The topic $trimmed has no piece number after #. manual() gives the topics.")
      text  <- whole(base)
      found <- pieceOf(base, text, n, pieceChars)
    yield found

  /** All of the text of the topic `base`, before the cut into pieces. */
  private def whole(base: String): Either[String, String] =
    if base.isEmpty then Right(topics)
    else
      val (pageName, part) = base.indexOf('/') match
        case -1 => (base, None)
        case at => (base.take(at), Some(base.drop(at + 1).trim))
      pages.find(_.name == pageName) match
        case None =>
          Left(s"The manual has no page $pageName. manual() gives the topics. The pages: ${Names.mkString(", ")}.")
        case Some(page) => part.fold(Right(outline(page))) { title =>
            section(page.text, title).toRight(
              s"The page $pageName has no part with the title \"$title\". manual() gives the topics."
            )
          }

  /** The start of `page`, before its first part, and the list of its parts as topics. */
  private def outline(page: Page): String =
    val lines = page.text.linesIterator.toVector
    val start = headings(page.text).headOption.fold(lines)(first => lines.take(first._1)).mkString("\n").stripTrailing()
    val parts = titles(page.text).map(title => s"  ${page.name}/$title")
    (start +: s"The parts of this page. manual(\"${page.name}/<title>\") gives one part:" +: parts).mkString("\n")

  /** The piece `n` of `text`, the text of the topic `base`: all of it when it fits `pieceChars`, else a piece of whole
    * lines with a note that gives its number and the next piece.
    */
  private def pieceOf(base: String, text: String, n: Int, pieceChars: Int): Either[String, String] =
    val all = pieces(text, pieceChars)
    if n < 1 || n > all.size then Left(s"The topic $base has ${all.size} pieces, from $base#1 to $base#${all.size}.")
    else if all.size == 1 then Right(all.head)
    else
      val next = if n < all.size then s" manual(\"$base#${n + 1}\") gives the next piece." else " It is the last piece."
      Right(s"${all(n - 1)}\n[Piece $n of ${all.size} of $base.$next]")

  /** `text` in pieces of whole lines, each one with at most `pieceChars` characters less room for the note. A line that
    * is longer than that gets cut into more pieces.
    */
  private def pieces(text: String, pieceChars: Int): Vector[String] =
    val room = pieceChars - 120
    if text.length <= pieceChars then Vector(text)
    else
      val lines = text.linesIterator.flatMap(line => if line.length <= room then Iterator(line) else line.grouped(room))
      lines
        .foldLeft(Vector.empty[String]) { (done, line) =>
          done.lastOption match
            case Some(last) if last.length + 1 + line.length <= room => done.init :+ s"$last\n$line"
            case _                                                   => done :+ line
        }

  /** The list of the topics: a line for each page with its title, and an indented line for each of its parts. */
  def topics: String =
    val lines = pages.flatMap { page =>
      s"${page.name}: ${page.title}" +: titles(page.text).map(title => s"  ${page.name}/$title")
    }
    val head =
      "The manual of the harness. manual(\"page\") gives the start of a page and its parts, and manual(\"page/part\") " +
        "gives one part. A long text comes in pieces: manual(\"page/part#2\") gives the piece 2."
    (head +: lines).mkString("\n")

  /** The titles of the parts of `text`: the headings of level 2. A line in a fence is not a heading. */
  private def titles(text: String): Vector[String] =
    headings(text).map(_._2)

  /** The index and the title of each heading of level 2 of `text`, apart from the lines in a fence. */
  private def headings(text: String): Vector[(Int, String)] =
    val lines   = text.linesIterator.toVector
    var inFence = false
    lines.zipWithIndex.flatMap { (line, index) =>
      if line.trim.startsWith("```") then
        inFence = !inFence
        None
      else Option.when(!inFence && line.startsWith("## "))(index -> line.stripPrefix("## ").trim)
    }

  /** The part of `text` with the title `title` (the case does not matter), from its heading to the next heading of
    * level 2, with no blank line at its end.
    */
  private def section(text: String, title: String): Option[String] =
    val lines = text.linesIterator.toVector
    val found = headings(text)
    found.indexWhere(_._2.toLowerCase(Locale.ROOT) == title.toLowerCase(Locale.ROOT)) match
      case -1 => None
      case at =>
        val start = found(at)._1
        val end   = found.lift(at + 1).fold(lines.length)(_._1)
        Some(lines.slice(start, end).mkString("\n").stripTrailing())

  /** `text` with each line `--8<-- "path:name"` replaced by the lines of the part `name` of the file of cells, read
    * with `cells` by the name of the file. Each line of the part gets the indent of the line of the include. An include
    * that `cells` cannot give stays as a note, so the text tells what is missing.
    */
  private[harness] def resolve(text: String, cells: String => Option[String]): String =
    text.linesIterator
      .map {
        case Include(indent, path, name) =>
          val file = path.substring(path.lastIndexOf('/') + 1)
          cells(file).flatMap(part(_, name)) match
            case Some(lines) => lines.map(line => if line.isEmpty then line else indent + line).mkString("\n")
            case None        => s"$indent[The cell $name of $file is not in the manual.]"
        case line => line
      }
      .mkString("\n")

  /** The lines between `// --8<-- [start:name]` and `// --8<-- [end:name]` of `source`. */
  private def part(source: String, name: String): Option[Vector[String]] =
    val lines = source.linesIterator.toVector
    val start = lines.indexWhere(_.trim == s"// --8<-- [start:$name]")
    val end   = lines.indexWhere(_.trim == s"// --8<-- [end:$name]")
    Option.when(start >= 0 && end > start)(lines.slice(start + 1, end))

  /** A line that includes a part of a file of cells: its indent, the path of the file and the name of the part. */
  private val Include = """^(\s*)--8<-- "([^":]+):([^"]+)"\s*$""".r

  /** The text of the resource `harness-manual/<name>`, or none. */
  private def resource(name: String): Option[String] =
    Option(getClass.getResourceAsStream(s"/harness-manual/$name")).map { in =>
      try String(in.readAllBytes(), UTF_8)
      finally in.close()
    }
