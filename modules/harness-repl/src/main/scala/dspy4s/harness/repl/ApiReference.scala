package dspy4s.harness.repl

import dspy4s.harness.guest.Mode

import java.nio.charset.StandardCharsets.UTF_8

/** The API reference (CODE_HARNESS_DESIGN.md, 5.1): the parts of the source text of the guest API that compile in a
  * cell of a mode. The harness and the MCP server both give it.
  *
  * The live sessions of 2026-11-10 gave this rule. The reference was the whole text, and a model in a work session told
  * the person that it could use the network, other sessions and `rlm`. Its mode gave none of them.
  *
  * The filter reads the source text and the table `Capability.all`, which the givens of the REPL also read. So a new
  * definition of the guest API needs no change here. A definition stays only when the mode gives each of these:
  *   - for a capability trait: the trait, as the bare `C` or as `C^`
  *   - for an `update def` of a capability trait: `C^`
  *   - for a `def`: each capability of its `using` clauses, `C^` for `C^`, and the bare `C` or `C^` for the bare `C`
  *
  * A definition that goes takes its comments with it. The filter reads the layout that the formatter gives. A
  * definition starts at the indent of its body, its next lines have a larger indent, and a head that ends with a colon
  * has a body.
  *
  * A file of `owners` belongs to a capability, and it stays whole only when the mode gives the bare `C` or `C^`. Only
  * the calls of that capability take or give the types of the file, so its comments name these calls. In a live session
  * of 2026-11-10, the work mode had no `Sessions`, and the model still named `tell`, `observe`, `zoom` and
  * `Sessions.start` from the comments of SessionTypes.scala.
  *
  * The comments of the guest files are text for the model. So each call of `api` has a description, and the comments
  * have no note for the review and no number of a section of the design: `docs/code-harness/blueprint.toml` holds them.
  * In a live session of 2026-11-11, the person asked why `api.write` had "just the name, no description".
  */
object ApiReference:

  /** The source files of the guest API, in the order of the reference. The build of harness-guest copies them. */
  val files: Vector[String] = Vector("Guest.scala", "SessionTypes.scala")

  /** The capability of each file of `files` that belongs to one. A file that is not here stays in each mode. */
  private val owners: Map[String, String] = Map("SessionTypes.scala" -> "Sessions")

  /** The parts of the source files that compile in a cell of `mode`, with a blank line between two files. */
  def apply(mode: Mode): String = parts(mode).map(file => lines(file.items).mkString("\n")).mkString("\n\n")

  /** The kept parts of one source file of the reference: its name and its items (docs/signatures/PROMPT_FORMS.md, 7.8,
    * step 3).
    */
  final case class File(name: String, items: Vector[Item]) derives CanEqual

  /** A kept item of a body: a definition, or one blank line between two definitions. The kept items have no blank line
    * at their end and no two blank lines together. A blank line comes first only in a body that starts with one.
    */
  enum Item derives CanEqual:
    case Blank

    /** A definition: its name (none for a definition with no name, for example `package` or `extension`), the comment
      * lines before it, its code, and for a definition with a body, the kept items of the body and the lines after it.
      * For a definition with a body, `code` is its head line.
      */
    case Definition(
        name    : Option[String],
        comments: Vector[String],
        code    : Vector[String],
        body    : Vector[Item],
        end     : Vector[String]
    )

  /** The kept files of the reference of `mode`, in the order of `files`. */
  def parts(mode: Mode, hostExec: Boolean = false): Vector[File] =
    files.zip(sources).collect {
      case (name, source) if givesFile(name, mode) => File(name, items(source, mode, hostExec))
    }

  /** The lines of the kept items `items`: each blank line, and the comments, the code, the body and the end of each
    * definition.
    */
  def lines(items: Vector[Item]): Vector[String] =
    items.flatMap {
      case Item.Blank                                          => Vector("")
      case Item.Definition(_, comments, code, inner, endLines) => comments ++ code ++ lines(inner) ++ endLines
    }

  /** True when `mode` gives the capability of the file `name`, or the file belongs to no capability. A file of an
    * unknown capability goes in each mode.
    */
  private def givesFile(name: String, mode: Mode): Boolean =
    owners.get(name).forall(owner => Capability.named(owner).exists(_.givenIn(mode, full = false)))

  /** The parts of the source text `source` that compile in a cell of `mode`. */
  def keep(source: String, mode: Mode): String = lines(items(source, mode)).mkString("\n")

  /** The kept items of the source text `source` for a cell of `mode`. */
  def items(source: String, mode: Mode, hostExec: Boolean = false): Vector[Item] =
    body(source.linesIterator.toVector, None, (capability, full) => capability.givenIn(mode, full, hostExec))

  /** The source text of each file, or a comment for a file that is not in this build. */
  private lazy val sources: Vector[String] = files.map { name =>
    Option(getClass.getResourceAsStream(s"/dspy4s/harness/guest/$name.txt")).fold(s"// $name is not in this build")(
      stream =>
        try String(stream.readAllBytes(), UTF_8)
        finally stream.close()
    )
  }

  /** A part of a body: a definition with the comments before it, or the blank lines between two definitions. */
  private enum Piece:
    case Definition(comments: Vector[String], code: Vector[String])
    case Gap

  /** The kept items of the body `lines` for a cell of `mode`. `owner` is the capability of the trait of the body. A
    * blank line stays between two definitions that stay, when the text had one between them.
    */
  private def body(
      lines    : Vector[String],
      owner    : Option[Capability],
      available: (Capability, Boolean) => Boolean
  ): Vector[Item] =
    val all     = pieces(lines)
    val leading = all.headOption.exists { case Piece.Gap => true; case _ => false }
    // A gap of the text is `Blank` here, and the fold below keeps it only between two kept definitions.
    val kept = all.flatMap {
      case Piece.Definition(comments, code) => definition(comments, code, owner, available)
      case Piece.Gap                        => Some(Item.Blank)
    }
    kept.foldLeft((Vector.empty[Item], false)) {
      case ((out, _), Item.Blank)                 => (out, true)
      case ((out, gap), defined: Item.Definition) =>
        val blank = if gap && (out.nonEmpty || leading) then Vector(Item.Blank) else Vector.empty
        (out ++ blank :+ defined, false)
    }._1

  /** The definition with the comments `comments` and the code `code`, with its body filtered, or `None` when the mode
    * does not give what it needs.
    */
  private def definition(
      comments : Vector[String],
      code     : Vector[String],
      owner    : Option[Capability],
      available: (Capability, Boolean) => Boolean
  ): Option[Item.Definition] =
    code.headOption.fold(Option(new Item.Definition(None, comments, code, Vector.empty, Vector.empty))) { head =>
      val capability = traitName(head).flatMap(Capability.named)
      val needs      = capability.map(_ -> false).toVector ++ defNeeds(code, owner)
      Option.when(needs.forall((c, full) => available(c, full))) {
        if !head.trim.endsWith(":") then new Item.Definition(nameOf(head), comments, code, Vector.empty, Vector.empty)
        else
          val (inner, after) = code.tail.span(line => line.trim.isEmpty || indentOf(line) > indentOf(head))
          new Item.Definition(nameOf(head), comments, Vector(head), body(inner, capability, available), after)
      }
    }

  /** The name of the definition with the head line `head`: the name after its keyword, for example `read` for
    * `def read(path: String): String`, or none for a head with no such keyword.
    */
  private def nameOf(head: String): Option[String] = NamedHead.findFirstMatchIn(head).map(_.group(1))

  /** The capabilities that a `def` needs, each with true for `C^`: those of its `using` clauses, and `C^` of `owner`
    * for an `update def`. Another definition needs none.
    */
  private def defNeeds(code: Vector[String], owner: Option[Capability]): Vector[(Capability, Boolean)] =
    code.headOption.filter(isDef).fold(Vector.empty) { head =>
      val text    = code.mkString(" ")
      val clauses = UsingClause.findAllMatchIn(text.take(bodyStart(text, 0, 0))).map(_.group(1)).toVector
      val usings  = clauses.flatMap(clause =>
        UsingType.findAllMatchIn(clause).flatMap(m => Capability.named(m.group(1)).map(_ -> (m.group(2) == "^")))
      )
      val update = owner.filter(_ => UpdateDef.findFirstIn(head).nonEmpty).map(_ -> true)
      usings ++ update
    }

  /** The pieces of the body `lines`. A definition starts at the indent of the first line. */
  private def pieces(lines: Vector[String]): Vector[Piece] =
    val indent   = lines.find(_.trim.nonEmpty).fold(0)(indentOf)
    val result   = Vector.newBuilder[Piece]
    var comments = Vector.empty[String]
    var code     = Vector.empty[String]
    var blanks   = 0

    def close(): Unit = if comments.nonEmpty || code.nonEmpty then result += Piece.Definition(comments, code): Unit

    lines.foreach { line =>
      val open = comments.nonEmpty || code.nonEmpty
      if line.trim.isEmpty then blanks += 1
      else if open && (indentOf(line) > indent || closes(line)) then
        // A next line of the open definition, or of the doc comment before it.
        val next = Vector.fill(blanks)("") :+ line
        if code.isEmpty then comments ++= next else code ++= next
        blanks = 0
      else if open && code.isEmpty && blanks == 0 then
        // The head of a definition just after its comments.
        if isComment(line) then comments :+= line else code :+= line
      else
        close()
        if blanks > 0 then result += Piece.Gap: Unit
        blanks = 0
        if isComment(line) then
          comments = Vector(line)
          code = Vector.empty
        else
          comments = Vector.empty
          code = Vector(line)
    }
    close()
    result.result()

  /** The index of the `=` before the body of the definition `text`, or the length of `text` when it has no body. A `=`
    * inside brackets, for example of a default value, does not count.
    */
  @annotation.tailrec
  private def bodyStart(text: String, i: Int, depth: Int): Int =
    if i >= text.length then text.length
    else
      text(i) match
        case '(' | '[' | '{'                                => bodyStart(text, i + 1, depth + 1)
        case ')' | ']' | '}'                                => bodyStart(text, i + 1, depth - 1)
        case '=' if depth == 0 && !text.startsWith("=>", i) => i
        case _                                              => bodyStart(text, i + 1, depth)

  private def indentOf(line: String): Int = line.indexWhere(_ != ' ').max(0)

  /** True for a line that closes the brackets or the body of the definition before it. */
  private def closes(line: String): Boolean =
    val trimmed = line.trim
    trimmed.startsWith(")") || trimmed.startsWith("]") || trimmed.startsWith("}") || trimmed.startsWith("end ")

  /** True for a comment line, or a line of annotations only, which belong to the next definition. */
  private def isComment(line: String): Boolean =
    val trimmed = line.trim
    trimmed.startsWith("/*") || trimmed.startsWith("//") || Annotations.matches(trimmed)

  private def isDef(head: String): Boolean = DefHead.findPrefixOf(head.trim).nonEmpty

  private def traitName(head: String): Option[String] = TraitHead.findFirstMatchIn(head).map(_.group(1))

  private val NamedHead   = raw"\b(?:def|trait|object|class|enum|type|val|var|given)\s+([\w$$]+)".r
  private val DefHead     = raw"(?:@\S+\s+|[\w\[\]]+\s+)*def\s".r
  private val TraitHead   = raw"\btrait\s+(\w+)".r
  private val UpdateDef   = raw"\bupdate\s+def\b".r
  private val UsingClause = raw"\(using\s+([^()]*)\)".r
  private val UsingType   = raw"(?:^|,)\s*(?:\w+\s*:\s*)?(\w+)(\^?)\s*(?=,|$$)".r
  private val Annotations = raw"(?:@[\w.]+\s*)+".r
