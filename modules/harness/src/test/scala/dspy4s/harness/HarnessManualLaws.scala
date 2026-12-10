package dspy4s.harness

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters.*

/** The laws of the manual that a cell reads with `manual(topic)` (the request of 2026-12-02): the pages of
  * site/docs/harness, with each include of a cell resolved, as topics of a page or of one part of a page.
  */
class HarnessManualLaws extends munit.FunSuite:

  /** The folder site/docs/harness of the repository, from the folder of the tests up. */
  private def docs: Path =
    Iterator
      .iterate(Path.of("").toAbsolutePath)(_.getParent)
      .takeWhile(_ != null)
      .map(_.resolve("site/docs/harness"))
      .find(Files.isDirectory(_))
      .getOrElse(fail("no folder site/docs/harness above the folder of the tests"))

  private def sources: Map[String, String] =
    val files = Files.list(docs)
    try files.iterator.asScala
        .filter(_.getFileName.toString.endsWith(".md"))
        .map(p => p.getFileName.toString.stripSuffix(".md") -> Files.readString(p))
        .toMap
    finally files.close()

  private def headings(text: String): Vector[String] =
    text.linesIterator.filter(_.startsWith("## ")).map(_.stripPrefix("## ").trim).toVector

  /** The size of a piece with the default limit of a cell output. */
  private def pieces: Int = HarnessManual.pieceChars(HarnessLimits().maxObservation)

  private def read(topic: String, size: Int = pieces): String =
    HarnessManual.read(topic, size).fold(e => fail(s"$topic: $e"), identity)

  test("Manual: the bundle holds each page of site/docs/harness, and no other page") {
    assertEquals(HarnessManual.pages.map(_.name).toSet, sources.keySet)
  }

  test("Manual: each page holds the cells of its includes, and no include line stays") {
    HarnessManual.pages.foreach(page => assert(!page.text.contains("--8<--"), s"${page.name}:\n${page.text}"))
    // The include of index.md names the part first-cell of doc-cells/index.scala.
    assert(full("index/The parts").contains("""val readme = read("README.md")"""), full("index/The parts"))
    // An include in a list item keeps the indent of its line, so the code stays in the item: the include of the part
    // repo-in-temp of doc-cells/sandbox.scala is indented in sandbox.md.
    val include = Files.readString(docs.resolve("sandbox.md")).linesIterator.find(_.contains(":repo-in-temp\""))
    val indent  = include.fold(fail("no include of repo-in-temp in sandbox.md"))(_.takeWhile(_ == ' '))
    assert(indent.nonEmpty, include.toString)
    val part = full("sandbox/What a command can do")
    assert(part.contains(s"\n${indent}println(exec(init))\n"), part)
  }

  /** The note at the end of a piece: its number, the count of the pieces and the topic. */
  private def Note = """(?s)(.*)\n\[Piece (\d+) of (\d+) of ([^.]+)\.[^\]]*\]$""".r

  /** All of the text of `topic`: one answer, or each piece with no note, joined with new lines. */
  private def full(topic: String): String =
    read(topic) match
      case Note(text, "1", count, _) =>
        (text +: (2 to count.toInt).map(n => noteless(read(s"$topic#$n")))).mkString("\n")
      case text => text

  private def noteless(text: String): String =
    text match
      case Note(body, _, _, _) => body
      case other               => other

  test("Manual: the empty topic lists each page with its title, and each part of each page") {
    val list = full("")
    sources.foreach { (name, text) =>
      assert(list.contains(name), s"$name:\n$list")
      headings(text).foreach(title => assert(list.contains(s"$name/$title"), s"$name/$title:\n$list"))
    }
    HarnessManual.pages.foreach(page => assert(list.contains(page.title), s"${page.title}:\n$list"))
  }

  test("Manual: a page gives its start and the list of its parts, and a page and a title give only that part") {
    sources.foreach { (name, text) =>
      val start = read(name)
      assert(start.startsWith(text.linesIterator.next()), s"$name:\n$start")
      assert(headings(start).isEmpty, s"$name:\n$start")
      headings(text).foreach { title =>
        assert(start.contains(s"  $name/$title"), s"$name/$title:\n$start")
        val part = full(s"$name/$title")
        assert(part.startsWith(s"## $title"), s"$name/$title:\n$part")
        assertEquals(headings(part), Vector(title), s"$name/$title:\n$part")
      }
    }
    // The case of the title does not matter, and the spaces at the ends of the topic do not matter.
    assertEquals(read(" sessions/scopes "), read("sessions/Scopes"))
  }

  // A live check of 2026-12-02: manual("memory") gave all of the page, and the model saw only its first 4,000
  // characters, so it missed the part that answered the question of the person.
  test("Manual: a long part comes in pieces that name the next piece, and the pieces give the whole part") {
    // With the default limit of 16,000 characters, no part of the manual needs pieces. The law uses the old limit.
    val size                        = 3_600
    def read(topic: String): String = HarnessManual.read(topic, size).fold(e => fail(s"$topic: $e"), identity)
    def full(topic: String): String =
      read(topic) match
        case Note(text, "1", count, _) =>
          (text +: (2 to count.toInt).map(n => noteless(read(s"$topic#$n")))).mkString("\n")
        case text => text
    val topic = "inspector/The pages"
    val first = read(topic)
    val count = first match
      case Note(_, "1", n, `topic`) => n.toInt
      case other                    => fail(s"no note of a first piece:\n${other.takeRight(300)}")
    assert(count >= 2, count.toString)
    (1 until count).foreach(n =>
      assert(read(s"$topic#$n").endsWith(s"""manual("$topic#${n + 1}") gives the next piece.]"""))
    )
    assert(read(s"$topic#$count").endsWith("It is the last piece.]"))
    val source = Files.readString(docs.resolve("inspector.md"))
    val at     = source.indexOf("## The pages")
    val part   = source.substring(at, source.indexOf("\n## ", at + 1)).stripTrailing()
    assertEquals(full(topic), part)
    Vector(s"$topic#0", s"$topic#${count + 1}", s"$topic#x").foreach(t => assert(HarnessManual.read(t, size).isLeft, t))
    assert(HarnessManual.read(s"$topic#2", pieces).isLeft, "the default limit gave more than one piece")
  }

  test("Manual: an unknown topic gives an error that names the topics") {
    Vector("no-such-page", "sessions/No such part", "sessions/").foreach { topic =>
      val error = HarnessManual.read(topic, pieces).fold(identity, text => fail(s"$topic gave a text:\n$text"))
      assert(error.contains("manual()") && error.contains("sessions"), s"$topic: $error")
    }
  }

  test("Manual: for each limit of a cell output, each answer of manual fits the output of a cell that the model sees") {
    // The model sees at most maxObservation characters of the output of a cell, and println adds a line end. The size
    // of a piece comes from the limit of the session (the review of 2026-12-09, finding 13). Below 900 characters, the
    // pieces keep their least size (`HarnessManual.MinPieceChars`).
    Vector(900, 4_000, HarnessLimits().maxObservation, 40_000).foreach { maxObservation =>
      val size    = HarnessManual.pieceChars(maxObservation)
      val answers =
        for
          page  <- HarnessManual.pages
          topic <- "" +: page.name +: headings(page.text).map(title => s"${page.name}/$title")
          piece <- read(topic, size) match
                     case Note(_, "1", count, _) => (1 to count.toInt).map(n => read(s"$topic#$n", size))
                     case text                   => Vector(text)
        yield topic -> piece
      answers.foreach((topic, text) =>
        assert(text.length <= maxObservation - 100, s"limit $maxObservation: $topic has ${text.length} characters")
      )
    }
    assertEquals(HarnessManual.pieceChars(1), HarnessManual.MinPieceChars)
  }
