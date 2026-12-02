package dspy4s.harness.cli

import dspy4s.harness.kernel.{Entry, Logged, Meta, Source, Taint}
import org.jline.utils.AttributedString

import scala.util.Random

/** The laws of the Markdown of the text of the model in the line editor (CLI_SCREEN.md, 15): the rows of
  * `MarkdownRows.of`, their styles, their width and their safety.
  */
class MarkdownLaws extends munit.FunSuite:

  private val g = Glyphs.unicode

  private def rows(text: String, width: Int = 200, glyphs: Glyphs = g): Vector[Row] =
    MarkdownRows.of(text, width, glyphs)

  private def plain(text: String, width: Int = 200, glyphs: Glyphs = g): Vector[String] =
    rows(text, width, glyphs).map(_.plain)

  /** The columns of `text` in a terminal, as JLine counts them. */
  private def columns(text: String): Int = AttributedString(text).columnLength

  private def span(text: String, tone: Tone = Tone.Plain, marks: Set[Mark] = Set.empty): Span = Span(text, tone, marks)

  // ── The styles ──

  test("CLI Markdown: the reply of the task shows its list with bullets, and no mark of Markdown") {
    val reply = """Here is what I can do in this folder, `/Users/jpablo/GitHub/dspy4s`. I work in steps.
        |
        |The calls a cell can make:
        |
        |- **Read files**: `read(path)` gives the text of a file under the session folder.
        |- **Run commands**: `exec(command)` runs `/bin/sh -c` in the session folder.
        |
        |What I cannot do: reach the network from a command, read secret paths (`.ssh`, `.aws`, ...).""".stripMargin
    assertEquals(
      plain(reply),
      Vector(
        "Here is what I can do in this folder, /Users/jpablo/GitHub/dspy4s. I work in steps.",
        "",
        "The calls a cell can make:",
        "",
        "• Read files: read(path) gives the text of a file under the session folder.",
        "• Run commands: exec(command) runs /bin/sh -c in the session folder.",
        "",
        "What I cannot do: reach the network from a command, read secret paths (.ssh, .aws, ...)."
      )
    )
    assertEquals(
      rows(reply)(4),
      Row(Vector(
        span("• "),
        span("Read files", marks = Set(Mark.Bold)),
        span(": "),
        span("read(path)", Tone.Code),
        span(" gives the text of a file under the session folder.")
      ))
    )
  }

  test("CLI Markdown: strong, emphasis, a line through, inline code and a link get their styles, and their marks go") {
    assertEquals(
      rows("**Read** *the* ~~old~~ `file` [docs](https://example.com/docs) now"),
      Vector(Row(Vector(
        span("Read", marks = Set(Mark.Bold)),
        span(" "),
        span("the", marks = Set(Mark.Italic)),
        span(" "),
        span("old", marks = Set(Mark.Strike)),
        span(" "),
        span("file", Tone.Code),
        span(" "),
        span("docs", marks = Set(Mark.Underline)),
        span(" (https://example.com/docs)", Tone.Dim),
        span(" now")
      )))
    )
  }

  test("CLI Markdown: a _ inside a word, a * between spaces and a ~ alone stay text") {
    val text = "Set max_steps_per_turn to 5. The cost is 2 * 3 * 4 units, about ~10 files, and 5~10 or 20~30 lines."
    assertEquals(plain(text), Vector(text))
  }

  test("CLI Markdown: a line end in a paragraph stays a line end") {
    assertEquals(plain("first line\nsecond line"), Vector("first line", "second line"))
  }

  test("CLI Markdown: a heading is bold with no #, a quote has a bar, and a rule is a line of rule glyphs") {
    val text = "# Title\n\n> quoted text\n> more\n\n---\n\nend"
    assertEquals(
      rows(text, 30),
      Vector(
        Row(Vector(span("Title", marks = Set(Mark.Bold)))),
        Row(Vector.empty),
        Row(Vector(span("│ ", Tone.Dim), span("quoted text"))),
        Row(Vector(span("│ ", Tone.Dim), span("more"))),
        Row(Vector.empty),
        Row(Vector(span("─" * 30, Tone.Dim))),
        Row(Vector.empty),
        Row(Vector(span("end")))
      )
    )
    assertEquals(plain("***", 200), Vector("─" * 40))
  }

  test("CLI Markdown: a link shows its URL only when the URL is not its text") {
    val text = "[https://a.io](https://a.io) and <https://b.io> and [the docs](https://c.io/docs) and " +
      "[Screen.scala](modules/x/Screen.scala:12) and <a@b.io>"
    assertEquals(
      plain(text),
      Vector(
        "https://a.io and https://b.io and the docs (https://c.io/docs) and Screen.scala (modules/x/Screen.scala:12) " +
          "and a@b.io"
      )
    )
  }

  // ── The blocks ──

  test("CLI Markdown: a code block keeps each line in full after a bar, and a fence with no end is a code block") {
    val text = "Look:\n\n```scala\nval x = 1\n  val y = 2\n```\n\nand\n\n```\nopen fence\nwith no end"
    assertEquals(
      plain(text),
      Vector("Look:", "", "│ val x = 1", "│   val y = 2", "", "and", "", "│ open fence", "│ with no end")
    )
    val long = "val total = items.map(_.price).sum + shipping + taxes"
    assertEquals(plain(s"```\n$long\n```", 20), Vector(s"│ $long"))
    assertEquals(
      rows("```\nval x = 1\n```").head,
      Row(Vector(span("│ ", Tone.Dim), span("val x = 1")))
    )
  }

  test("CLI Markdown: an ordered list keeps the numbers of the source, and a nested list indents under its item") {
    assertEquals(
      plain("3. three\n4. four\n   - sub a\n   - sub b\n5. five"),
      Vector("3. three", "4. four", "   • sub a", "   • sub b", "5. five")
    )
  }

  test("CLI Markdown: a loose list keeps a blank row between its items, and a tight list has none") {
    assertEquals(plain("- a\n\n- b"), Vector("• a", "", "• b"))
    assertEquals(plain("- a\n- b"), Vector("• a", "• b"))
  }

  test("CLI Markdown: a table that fits shows its columns in line, with the header in bold and the alignment") {
    val table = "| name | size |\n|:---|---:|\n| a.txt | 12 |\n| notes.md | 3 |"
    assertEquals(
      plain(table),
      Vector("name     │ size", "─────────┼─────", "a.txt    │   12", "notes.md │    3")
    )
    val header = rows(table).head.spans
    assert(header.contains(span("name", marks = Set(Mark.Bold))), header.toString)
    assert(header.contains(span("size", marks = Set(Mark.Bold))), header.toString)
  }

  test("CLI Markdown: a table wider than the width shows each row on one line, which wraps") {
    val table = "| name | size |\n|:---|---:|\n| a.txt | 12 |\n| notes.md | 3 |"
    assertEquals(plain(table, 12), Vector("name │ size", "a.txt │ 12", "notes.md │ 3"))
    val wide = "| first column | second column |\n|---|---|\n| one two three four five | six seven eight nine |"
    val out  = plain(wide, 20)
    assert(out.forall(columns(_) <= 20), out.mkString("\n"))
    assertEquals(
      out.mkString(" ").split(' ').filter(w => w.nonEmpty && w != "│").toVector,
      "first column second column one two three four five six seven eight nine".split(' ').toVector
    )
  }

  test("CLI Markdown: the ASCII glyphs give - for a bullet, | for a code block and + in a table") {
    val text = "- item\n\n```\ncode\n```\n\n| a | b |\n|---|---|\n| c | d |"
    assertEquals(plain(text, 40, Glyphs.ascii), Vector("- item", "", "| code", "", "a | b", "--+--", "c | d"))
  }

  // ── The width ──

  test("CLI Markdown: a paragraph wraps at the width, and the next lines of a list item start under its text") {
    assertEquals(
      plain("- one two three four five six seven eight nine ten", 20),
      Vector("• one two three four", "  five six seven", "  eight nine ten")
    )
    // The same text at another width gives the rows of that width.
    assertEquals(
      plain("- one two three four five six seven eight nine ten", 80),
      Vector("• one two three four five six seven eight nine ten")
    )
  }

  test("CLI Markdown: a word wider than the width breaks at the width, and a wide character counts two columns") {
    assertEquals(plain("abcdefghijklmnopqrstuvwxyz", 10), Vector("abcdefghij", "klmnopqrst", "uvwxyz"))
    assertEquals(plain("ab 宽字符宽字符", 10), Vector("ab", "宽字符宽字", "符"))
  }

  test("CLI Markdown: no row is wider than the width, apart from the lines of a code block") {
    val random = Random(11)
    (1 to 300).foreach { _ =>
      val text  = MarkdownLaws.document(random, code = false, controls = false)
      val width = 30 + random.nextInt(51)
      val out   = plain(text, width)
      assert(out.forall(columns(_) <= width), s"width $width\n$text\n--\n${out.mkString("\n")}")
    }
  }

  test("CLI Markdown: each character of a text with no Markdown marks shows") {
    val words = Vector(
      "alpha",
      "max_steps_per_turn",
      "a_b_c",
      "_",
      "2",
      "*",
      "3.5",
      "(x)",
      "end.",
      ":",
      ";",
      "?",
      "!",
      "x,y",
      "path/to/file.txt",
      "/bin/sh",
      "--long-flag",
      "C++",
      "a+b",
      "100%",
      "@user",
      "e.g.",
      "[x]",
      "https://example.com/a",
      "宽字符"
    )
    val random = Random(5)
    (1 to 300).foreach { _ =>
      val lines = Vector.fill(1 + random.nextInt(5)) {
        // The first word of a line is a letter word, so no line starts a list, a heading or a quote.
        ("start" +: Vector.fill(random.nextInt(12))(words(random.nextInt(words.size)))).mkString(" ")
      }
      val text  = lines.mkString(if random.nextBoolean() then "\n" else "\n\n")
      val width = 10 + random.nextInt(60)
      val out   = plain(text, width)
      assertEquals(out.mkString.filterNot(_.isWhitespace), text.filterNot(_.isWhitespace), s"width $width\n$text")
    }
  }

  // The live block renders the draft again at each frame of 125 ms (CLI_SCREEN.md, 15).
  test("CLI Markdown: a text of 200 KB draws in linear time") {
    val random = Random(3)
    val words  = Vector("alpha", "**bold**", "`code`", "\\*", "a_b", "[link](https://x.io)", "宽字符", "&amp;")
    val line   = Vector.fill(40)(words(random.nextInt(words.size))).mkString(" ")
    val long   = Vector.fill(10_000)(words(random.nextInt(words.size))).mkString(" ")
    val text   = (Vector.fill(400)(line) :+ long).mkString("\n") + "\n\n- " + Vector.fill(200)(line).mkString("\n- ")
    assert(text.length > 200_000, text.length.toString)
    // A first run at another width warms the JVM. The renderer keeps the rows of its last text.
    rows(text, 79): Unit
    val start = System.nanoTime()
    val out   = rows(text, 80)
    val spent = (System.nanoTime() - start) / 1_000_000
    assert(out.nonEmpty)
    assert(spent < 1_000, s"the renderer took $spent ms for ${text.length} characters")
  }

  // ── The safety ──

  /** True for a character that a span may not hold: a control character or a mark of the direction of the text. */
  private def unsafe(c: Char): Boolean =
    Character.isISOControl(c) || c == '\u061c' || c == '\u200e' || c == '\u200f' ||
      (c >= '\u202a' && c <= '\u202e') ||
      (c >= '\u2066' && c <= '\u2069')

  private def assertSafe(text: String, width: Int = 40): Unit =
    val bad = rows(text, width).flatMap(_.spans).filter(_.text.exists(unsafe))
    assert(bad.isEmpty, s"${text.map(c => if unsafe(c) then f"\\u${c.toInt}%04x" else c.toString).mkString}\n$bad")

  test("CLI Markdown: the text of the model makes no escape sequence, in each kind of node") {
    val payloads = Vector(
      "\u001b[31m",
      "\u009b31m",
      "\u0007",
      "a\rb",
      "\u001b]0;title\u0007",
      "\u202e",
      "\u2066",
      "&#27;[2J",
      "&#x9b;",
      "&#7;",
      "&#x202E;",
      "&#13;"
    )
    val carriers: Vector[String => String] = Vector(
      p => s"text $p text",
      p => s"`code $p`",
      p => s"```\n$p\n```",
      p => s"    indented $p",
      p => s"[link $p](https://x.io/$p)",
      p => s"[link](https://x.io/a$p)",
      p => s"[link](<https://x.io/a$p>)",
      p => s"![alt $p](https://x.io/$p)",
      p => s"# head $p",
      p => s"> quote $p",
      p => s"- item $p",
      p => s"1. item $p",
      p => s"| a | b |\n|---|---|\n| $p | c |",
      p => s"<span>$p</span>",
      p => s"<div>\n$p\n</div>",
      p => s"~~$p~~ **$p** *$p*",
      p => s"line $p  \nnext"
    )
    for p <- payloads; c <- carriers do assertSafe(c(p))
  }

  test("CLI Markdown: random text with control characters gives no span with one") {
    val random = Random(23)
    (1 to 300).foreach(_ =>
      assertSafe(MarkdownLaws.document(random, code = true, controls = true), 20 + random.nextInt(60))
    )
  }

  test("CLI: the plain lines show the source of the Markdown of a reply") {
    val reply = Logged(3, Meta(1000L, Source.Harness, Taint.Trusted, true), Entry.Acted("", "**x** and `y`", None))
    assertEquals(entryText(reply, ReasoningView.Off), Some("**x** and `y`"))
  }

object MarkdownLaws:

  // ── A generator of documents ──

  private val plainWords = Vector(
    "alpha",
    "beta",
    "gamma",
    "delta",
    "max_steps_per_turn",
    "2 * 3",
    "end.",
    "x,y",
    "abcdefghijklmnopqrstuvwxyzabcdefghijklmnopqrstuvwxyz",
    "宽字符宽字符宽字符宽字符宽字符宽字符宽字符"
  )
  private val markWords = Vector(
    "**bold**",
    "*it*",
    "`code`",
    "~~gone~~",
    "[link](https://example.com/a/long/path)",
    "<https://example.com>",
    "&amp;",
    "\\*",
    "<b>",
    "![img](https://example.com/i.png)"
  )
  private val controlWords =
    Vector("\u001b[31m", "&#27;[2J", "\u202e", "\u009b", "\u0007", "\r", "&#x9b;", "\u001b]8;;x\u0007", "\t")
  private val starters = Vector("", "", "", "- ", "1. ", "> ", "# ", "> - ", "- > ", "* ")
  private val table    = "| a | b |\n|---|--:|\n| one two three | four |"

  /** A random document of a few lines: words, marks of Markdown, the starts of blocks, and a table. With `code`, a line
    * can open or close a fence or start a code block with four spaces. With `controls`, a word can be a control
    * character or a reference to one.
    */
  def document(random: Random, code: Boolean, controls: Boolean): String =
    val words = plainWords ++ markWords ++ (if controls then controlWords else Vector.empty)
    val more  = if code then Vector("```", "    ") else Vector.empty
    Vector.fill(1 + random.nextInt(6)) {
      if random.nextInt(10) == 0 then table
      else
        val start = (starters ++ more)(random.nextInt(starters.size + more.size))
        start + Vector.fill(1 + random.nextInt(12))(words(random.nextInt(words.size))).mkString(" ")
    }.mkString(if random.nextBoolean() then "\n" else "\n\n")
