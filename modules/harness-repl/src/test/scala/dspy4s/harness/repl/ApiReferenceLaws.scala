package dspy4s.harness.repl

import dspy4s.harness.guest.{Access, Mode}

import java.nio.charset.StandardCharsets.UTF_8

/** The laws of the filter of the API reference (CODE_HARNESS_DESIGN.md, 5.1). The laws of `ReferenceLaws` in the
  * harness compare the reference with a real REPL. These laws check the text that the filter keeps.
  */
class ApiReferenceLaws extends munit.FunSuite:

  private val levels = Access.values.toVector

  /** Each mode: seven capabilities with three levels. */
  private val modes: Vector[Mode] =
    for
      files    <- levels
      shell    <- levels
      network  <- levels
      llm      <- levels
      sessions <- levels
      children <- levels
      store    <- levels
    yield Mode(files, shell, network, llm, sessions, children, store)

  /** The names of the definitions of `text`. */
  private def names(text: String): Set[String] = raw"\bdef\s+(\w+)".r.findAllMatchIn(text).map(_.group(1)).toSet

  /** The modes with one capability of `mode` one level higher. */
  private def above(mode: Mode): Vector[Mode] =
    def up(a: Access): Option[Access] = levels.lift(a.ordinal + 1)
    Vector(
      up(mode.files).map(a => mode.copy(files = a)),
      up(mode.shell).map(a => mode.copy(shell = a)),
      up(mode.network).map(a => mode.copy(network = a)),
      up(mode.llm).map(a => mode.copy(llm = a)),
      up(mode.sessions).map(a => mode.copy(sessions = a)),
      up(mode.children).map(a => mode.copy(children = a)),
      up(mode.store).map(a => mode.copy(store = a))
    ).flatten

  test("ApiReference: full mode with host execution includes the whole source text of the guest API") {
    val whole = ApiReference.files.map { name =>
      val stream = getClass.getResourceAsStream(s"/dspy4s/harness/guest/$name.txt")
      try String(stream.readAllBytes(), UTF_8).linesIterator.mkString("\n")
      finally stream.close()
    }
    val reference = ApiReference.parts(Mode.full, hostExec = true)
      .map(file => ApiReference.lines(file.items).mkString("\n")).mkString("\n\n")
    assertEquals(reference, whole.mkString("\n\n"))
    assert(!ApiReference(Mode.full).contains("HostShell"))
  }

  test("ApiReference: each call of the object api has a doc comment in the reference of the full mode") {
    // In a live session (70e1947a, 2026-11-11), the person asked why api.write had "just the name, no description".
    val lines = ApiReference(Mode.full).linesIterator.toVector
    val start = lines.indexWhere(_.contains("object api:"))
    val body  = lines.drop(start + 1).takeWhile(line => line.isEmpty || line.startsWith(" "))
    val bare  =
      body.indices.filter(i => body(i).trim.startsWith("def ") && !body.lift(i - 1).exists(_.trim.endsWith("*/")))
    assert(start >= 0, "the reference has no object api")
    assert(bare.isEmpty, s"calls with no description:\n${bare.map(i => body(i).trim).mkString("\n")}")
  }

  // In live runs of 2026-11-15 and 2026-11-16, the controller passed a journal seq to zoom(session, ref), because its
  // doc said "a part of the journal ... for example a cell", and it offered a Fork scope, which start refuses.
  test("ApiReference: the docs of zoom(session, ref) and start name a memory reference and the scopes of start") {
    val reference                        = ApiReference(Mode.full)
    def docOf(signature: String): String =
      val lines = reference.linesIterator.toVector
      val at    = lines.indexWhere(_.contains(signature))
      assert(at > 0, s"no $signature in the reference")
      lines.take(
        at
      ).reverse.takeWhile(line => !line.trim.startsWith("def ") && line.trim.nonEmpty).reverse.mkString(" ")
    val zoom = docOf("def zoom(session: SessionRef, ref: String)")
    assert(zoom.contains("memory") && zoom.contains("level.index") && !zoom.contains("journal"), zoom)
    val start = docOf("def start(goal: String, scope: Scope, strategy: StrategyName, loop: Int = 0)")
    Vector("Scratch", "Worktree", "Directory", "Home", "Fork").foreach(word => assert(start.contains(word), start))
  }

  test("ApiReference: the reference has no note for the review and no number of a section of the design") {
    // The model reads the reference. A note for the developers, as "A proposal for the review: section 5.1 names
    // edit", or a section number, as "(5.1)", means nothing to it.
    val notes = raw"A proposal for the review|CODE_HARNESS|\(\d+(\.\d+)?(, \d+(\.\d+)?)*\)".r
    val found = ApiReference(Mode.full).linesIterator.filter(line => notes.findFirstIn(line).nonEmpty).toVector
    assert(found.isEmpty, s"lines with a note for the developers:\n${found.mkString("\n")}")
  }

  test("ApiReference: a definition that goes takes its doc comment, and a trait that goes takes its members") {
    val reference = ApiReference(Mode.readOnly.copy(llm = Access.None, sessions = Access.None))
    assert(reference.contains("def read(path: String): String"), reference)
    // The bounded calls of a large file need only the bare Files, so a read-only mode has them (2026-12-06).
    Vector("def fileSize(path: String)", "def readLines(path: String, from: Long, count: Int)", "def grep(path: String")
      .foreach(text => assert(reference.contains(text), s"the reference has no $text"))
    Vector("Replaces the one place", "def edit", "Commands in the workspace", "def exec", "Starts a job", "def spawn")
      .foreach(text => assert(!reference.contains(text), s"the reference holds $text"))
  }

  test("ApiReference: a higher mode keeps each name of a lower mode, and no reference has two blank lines together") {
    val references = modes.map(mode => mode -> ApiReference(mode)).toMap
    modes.foreach { mode =>
      val reference = references(mode)
      assert(!reference.contains("\n\n\n"), s"$mode:\n$reference")
      above(mode).foreach { higher =>
        val lost = names(reference) -- names(references(higher))
        assert(lost.isEmpty, s"$higher loses ${lost.mkString(", ")} of $mode")
      }
    }
  }

  // ── The typed reference (docs/signatures/PROMPT_FORMS.md, 7.8, step 3) ──

  test("ApiReference: the text of the kept items is the text of the filter before round 5, for each mode") {
    modes.foreach(mode => assertEquals(ApiReference(mode), OldApiReference(mode), mode.toString))
    assertEquals(modes.size, 2_187)
  }

  test("ApiReference: each kept definition of object api has the name of its call") {
    val api = ApiReference.parts(Mode.full).flatMap(_.items).collectFirst {
      case ApiReference.Item.Definition(Some("api"), _, _, body, _) => body
    }.getOrElse(fail("no object api"))
    val named = api.collect { case ApiReference.Item.Definition(Some(name), _, _, _, _) => name }
    val text  = ApiReference.lines(api).mkString("\n")
    assertEquals(named.toSet, names(text))
    assert(named.contains("read") && named.contains("rlm"), named.toString)
  }

  test("ApiReference: the kept items have no blank line at the end of a body and no two blank lines together") {
    def valid(items: Vector[ApiReference.Item]): Boolean =
      !items.lastOption.contains(ApiReference.Item.Blank) &&
        items.zip(items.drop(1)).forall((a, b) => !(a == ApiReference.Item.Blank && b == ApiReference.Item.Blank)) &&
        items.forall {
          case ApiReference.Item.Definition(_, _, _, body, _) => valid(body)
          case ApiReference.Item.Blank                        => true
        }
    modes.foreach(mode => assert(ApiReference.parts(mode).forall(file => valid(file.items)), mode.toString))
  }
