package dspy4s.harness.inspect

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll

import scala.annotation.tailrec

import InspectorLaws.Markup

/** The laws of the Markdown of the chat view (docs/code-harness/OBSERVABILITY.md, 5.7 and L25). */
class MarkdownLaws extends ScalaCheckSuite:

  // ── Helpers ──

  private val Tag = """<(/?)([a-z0-9]+)((?: [a-z-]+(?:="[^"<>]*")?)*)>""".r

  /** The problems of `html`: a `<` or a `>` that is not a part of a tag of `Markdown.Tags`, a tag that does not close,
    * or a link whose target is not safe. An empty result means that the HTML is good.
    */
  private def problems(html: String): Vector[String] =
    @tailrec def scan(i: Int, open: List[String], found: Vector[String]): Vector[String] =
      if i >= html.length then found ++ open.map(t => s"<$t> does not close")
      else if html(i) == '>' then scan(i + 1, open, found :+ s"a bare > at $i")
      else if html(i) != '<' then scan(i + 1, open, found)
      else
        Tag.findPrefixMatchOf(html.substring(i)) match
          case None    => scan(i + 1, open, found :+ s"a bare < at $i: ${html.substring(i).take(40)}")
          case Some(m) =>
            val (closing, name, attrs) = (m.group(1) == "/", m.group(2), m.group(3))
            val bad                    = Vector(
              Option.when(!Markdown.Tags(name))(s"the tag $name"),
              """href="([^"]*)"""".r.findFirstMatchIn(attrs).map(_.group(1)).filterNot(Markdown.safe)
                .map(t => s"the link $t")
            ).flatten
            val next = i + m.end
            if name == "br" || name == "hr" then scan(next, open, found ++ bad)
            else if !closing then scan(next, name :: open, found ++ bad)
            else
              open match
                case `name` :: rest => scan(next, rest, found ++ bad)
                case _              => scan(next, open, found ++ bad :+ s"</$name> closes ${open.headOption}")
    scan(0, Nil, Vector.empty)

  private val pieces: Gen[String] = Gen.oneOf(
    Vector(
      "**",
      "*",
      "_",
      "__",
      "~~",
      "`",
      "``",
      "```",
      "```scala",
      "\n",
      "\n\n",
      " ",
      "  ",
      "a",
      "b c",
      "snake_case",
      "[",
      "]",
      "(",
      ")",
      "[x](https://example.com/a_(b))",
      "[y](javascript:alert(1))",
      "[z](site/docs/x.md)",
      "https://example.com/p.",
      "> ",
      "- ",
      "  - ",
      "1. ",
      "3) ",
      "# ",
      "### ",
      "---",
      "|",
      "| a | b |\n|---|:-:|\n",
      "\\*",
      "\\",
      "<",
      ">",
      "&",
      "\"",
      "'",
      Markup,
      "<script>alert(1)</script>",
      "~~~",
      "\t"
    )
  )

  private val texts: Gen[String] = Gen.listOf(pieces).map(_.mkString)

  // ── L25 ──

  property("Markdown L25: any text gives only the tags of the renderer, each one closed, and only safe links") {
    forAll(texts) { text =>
      val html = Markdown.html(text)
      assertEquals(problems(html), Vector.empty, s"text: ${text.take(300)}\nhtml: ${html.take(600)}")
      assert(!html.contains(Markup) && !html.contains("<script"), html)
    }
  }

  property("Markdown L31: any text gives only inline tags of the renderer as one line, each one closed") {
    forAll(texts) { text =>
      val line = Markdown.inline(text)
      assertEquals(problems(line), Vector.empty, s"text: ${text.take(300)}\nhtml: ${line.take(600)}")
      assert(!line.contains(Markup) && !line.contains("<script"), line)
      // A line has no block: no paragraph, heading, list, quote, table or fence.
      Vector("<p>", "<h", "<ul>", "<ol>", "<li>", "<blockquote>", "<table", "<div", "<pre", "<br>").foreach(tag =>
        assert(!line.contains(tag), s"$tag in $line")
      )
    }
  }

  test("Markdown L31: a line shows its inline parts, and a heading mark at its start goes away") {
    assertEquals(
      Markdown.inline("I **read** the `file` and *x*, see [a](https://example.com)."),
      "I <strong>read</strong> the <code>file</code> and <em>x</em>, see " +
        """<a href="https://example.com" rel="noopener noreferrer" target="_blank">a</a>."""
    )
    assertEquals(Markdown.inline("## The answer"), "The answer")
    assertEquals(Markdown.inline("a < b & **open"), "a &lt; b &amp; **open")
  }

  test("Markdown L25: a code fence keeps each line of its code, escaped, with its language and its colors") {
    val html = Markdown.html("Before:\n\n```scala\nval x = 1 < 2 && **y**\n  indented\n```\nAfter")
    assertEquals(
      html,
      "<p>Before:</p>" +
        """<div class="md-code"><div class="md-code-head"><span>scala</span><button data-copy-code>Copy</button>""" +
        """</div><pre><code><span class="t-keyword">val</span> <span class="t-def">x</span> = """ +
        """<span class="t-num">1</span> &lt; <span class="t-num">2</span> &amp;&amp; **y**""" +
        "\n  indented</code></pre></div><p>After</p>"
    )
    // Only a fence of Scala gets the colors of Scala (L26).
    assert(Markdown.html("```text\nval x = 1\n```").contains("<pre><code>val x = 1</code></pre>"))
    // A fence with no end holds the rest of the text.
    assert(Markdown.html("```\nopen\n*a*").endsWith("<pre><code>open\n*a*</code></pre></div>"))
  }

  test("Markdown L25: the inline parts, and a mark in a word or with no end stays text") {
    assertEquals(
      Markdown.html("a **b** *c* _d_ ~~e~~ `f *g*` snake_case_name 2 * 3 * 4 **open"),
      "<p>a <strong>b</strong> <em>c</em> <em>d</em> <del>e</del> <code>f *g*</code> snake_case_name " +
        "2 * 3 * 4 **open</p>"
    )
    assertEquals(Markdown.html("``a ` b``"), "<p><code>a ` b</code></p>")
    // An underscore after a letter opens no emphasis, also when a closing underscore comes later.
    assertEquals(Markdown.html("file_name_ and _x_"), "<p>file_name_ and <em>x</em></p>")
    assertEquals(Markdown.html("\\*not em\\*"), "<p>*not em*</p>")
    assertEquals(Markdown.html("line 1\nline 2\n\nnext"), "<p>line 1<br>line 2</p><p>next</p>")
  }

  test("Markdown L25: only a link to https, http or mailto gets an href") {
    assertEquals(
      Markdown.html("[docs](https://example.com/a_(b)) and https://example.com/x."),
      """<p><a href="https://example.com/a_(b)" rel="noopener noreferrer" target="_blank">docs</a> and """ +
        """<a href="https://example.com/x" rel="noopener noreferrer" target="_blank">https://example.com/x</a>.</p>"""
    )
    assertEquals(
      Markdown.html("[x](javascript:alert(1)) [Configuring](site/docs/x.md)"),
      """<p><span class="md-link" title="javascript:alert(1)">x</span> """ +
        """<span class="md-link" title="site/docs/x.md">Configuring</span></p>"""
    )
    // A reference of the memory is no link.
    assertEquals(Markdown.html("[0.13] The turn ended."), "<p>[0.13] The turn ended.</p>")
  }

  test("Markdown L25: the lists, with a nested list and the start of an ordered list") {
    assertEquals(
      Markdown.html("- a\n- b\n  - c\n\n3. x\n4. y"),
      "<ul><li><p>a</p></li><li><p>b</p><ul><li><p>c</p></li></ul></li></ul>" +
        """<ol start="3"><li><p>x</p></li><li><p>y</p></li></ol>"""
    )
    // A list item ends a paragraph.
    assertEquals(Markdown.html("Steps:\n1. one"), "<p>Steps:</p><ol><li><p>one</p></li></ol>")
  }

  test("Markdown L25: a table, a heading, a rule and a quote") {
    assertEquals(
      Markdown.html("| a | b |\n|---|--:|\n| `1` | 2 |"),
      """<div class="md-table"><table><thead><tr><th>a</th><th style="text-align:right">b</th></tr></thead>""" +
        """<tbody><tr><td><code>1</code></td><td style="text-align:right">2</td></tr></tbody></table></div>"""
    )
    assertEquals(
      Markdown.html("# Title\n## Part\n---\n> quoted *text*"),
      "<h3>Title</h3><h4>Part</h4><hr><blockquote><p>quoted <em>text</em></p></blockquote>"
    )
  }

  test("Markdown L25: a text with markup shows the markup as text") {
    val html = Markdown.html(s"$Markup\n\n**$Markup**")
    assert(!html.contains(Markup), html)
    assertEquals(html, s"<p>${Html.escape(Markup)}</p><p><strong>${Html.escape(Markup)}</strong></p>")
  }

  // ── The cases of the parser of commonmark-java (OBSERVABILITY.md, 5.7) ──

  /** The HTML of a link with a safe target. */
  private def a(url: String, label: String): String =
    s"""<a href="$url" rel="noopener noreferrer" target="_blank">$label</a>"""

  /** The text that a reader sees in `html`: no tag, and the references of `Html.escape` as their characters. */
  private def seen(html: String): String =
    html.replaceAll("<[^>]*>", "").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
      .replace("&#39;", "'").replace("&amp;", "&")

  test("Markdown L25: a mark that is not Markdown stays, also in a path and at the end of a heading") {
    val text = "Set max_steps_per_turn to 5. The cost is 2 * 3 * 4 units, about ~10 files, and 5~10 or 20~30 lines."
    assertEquals(Markdown.html(text), s"<p>$text</p>")
    assertEquals(Markdown.html("Match src/**/*.scala and *.md files."), "<p>Match src/**/*.scala and *.md files.</p>")
    assertEquals(Markdown.html("# Using C#"), "<h3>Using C#</h3>")
    assertEquals(Markdown.html("## Title ##"), "<h4>Title</h4>")
  }

  test("Markdown L25: each mark of Markdown goes: references, escapes, three stars, autolinks and a setext heading") {
    assertEquals(
      Markdown.html("Tom &amp; Jerry, &lt;div&gt;, &copy; and &#42;"),
      "<p>Tom &amp; Jerry, &lt;div&gt;, © and *</p>"
    )
    assertEquals(Markdown.html("\\<b\\> costs \\$5 \\& more"), "<p>&lt;b&gt; costs $5 &amp; more</p>")
    assertEquals(Markdown.html("line one\\\nline two"), "<p>line one<br>line two</p>")
    assertEquals(Markdown.html("***bold italic***"), "<p><em><strong>bold italic</strong></em></p>")
    assertEquals(
      Markdown.html("See <https://example.com> and <a@b.io>."),
      s"<p>See ${a("https://example.com", "https://example.com")} and ${a("mailto:a@b.io", "a@b.io")}.</p>"
    )
    assertEquals(Markdown.html("Title\n====="), "<h3>Title</h3>")
  }

  test("Markdown L25: a link with a ] in its label and a reference link are links") {
    assertEquals(Markdown.html("[`xs[0]`](https://x.io/a)"), s"<p>${a("https://x.io/a", "<code>xs[0]</code>")}</p>")
    assertEquals(
      Markdown.html("See [the docs][1].\n\n[1]: https://x.io/docs"),
      s"<p>See ${a("https://x.io/docs", "the docs")}.</p>"
    )
    // A text of only a definition shows its source.
    assertEquals(Markdown.html("[1]: https://x.io/docs"), s"<p>[1]: ${a("https://x.io/docs", "https://x.io/docs")}</p>")
  }

  test("Markdown L25: an image is a link to the image with its text, and the page loads nothing") {
    assertEquals(
      Markdown.html("![the diagram](https://x.io/d.png)"),
      s"<p>${a("https://x.io/d.png", "the diagram")}</p>"
    )
    // A link holds no other link: a URL or an image in its label is text.
    assertEquals(Markdown.html("[https://a.io](https://a.io)"), s"<p>${a("https://a.io", "https://a.io")}</p>")
    assertEquals(Markdown.html("[![i](https://x.io/i.png)](https://x.io)"), s"<p>${a("https://x.io", "i")}</p>")
  }

  test("Markdown L25: a bare URL is a link, and a mark after it stays out of it") {
    assertEquals(
      Markdown.html("See the docs (https://example.com/a)."),
      s"<p>See the docs (${a("https://example.com/a", "https://example.com/a")}).</p>"
    )
    assertEquals(
      Markdown.html("(see https://en.wikipedia.org/wiki/Foo_(bar))."),
      s"<p>(see ${a("https://en.wikipedia.org/wiki/Foo_(bar)", "https://en.wikipedia.org/wiki/Foo_(bar)")}).</p>"
    )
    assertEquals(
      Markdown.html("Read https://example.com/a_b_c now."),
      s"<p>Read ${a("https://example.com/a_b_c", "https://example.com/a_b_c")} now.</p>"
    )
    assertEquals(
      Markdown.html("**https://x.io/a**"),
      s"<p><strong>${a("https://x.io/a", "https://x.io/a")}</strong></p>"
    )
    // In a code span, a URL is code.
    assertEquals(Markdown.html("`https://x.io/a`"), "<p><code>https://x.io/a</code></p>")
  }

  test("Markdown L25: the blocks of a model: a table after a line, an indented code block, a tab and a lazy quote") {
    assertEquals(
      Markdown.html("The files:\n| name | size |\n|---|--:|\n| a.txt | 12 |"),
      """<p>The files:</p><div class="md-table"><table><thead><tr><th>name</th><th style="text-align:right">size""" +
        """</th></tr></thead><tbody><tr><td>a.txt</td><td style="text-align:right">12</td></tr></tbody></table></div>"""
    )
    assertEquals(
      Markdown.html("| a | b |\n|--|--|\n| 1 | 2 |"),
      """<div class="md-table"><table><thead><tr><th>a</th><th>b</th></tr></thead><tbody><tr><td>1</td><td>2</td>""" +
        "</tr></tbody></table></div>"
    )
    assertEquals(
      Markdown.html("Run this:\n\n    sbt test\n      sbt run"),
      """<p>Run this:</p><div class="md-code"><div class="md-code-head"><span></span><button data-copy-code>Copy""" +
        "</button></div><pre><code>sbt test\n  sbt run</code></pre></div>"
    )
    assertEquals(
      Markdown.html("3. three\n4. four\n   - sub a\n   - sub b\n5. five"),
      """<ol start="3"><li><p>three</p></li><li><p>four</p><ul><li><p>sub a</p></li><li><p>sub b</p></li></ul></li>""" +
        "<li><p>five</p></li></ol>"
    )
    assertEquals(
      Markdown.html("1. one\n\t- sub a\n2. two"),
      "<ol><li><p>one</p><ul><li><p>sub a</p></li></ul></li><li><p>two</p></li></ol>"
    )
    assertEquals(Markdown.html("> line one\nline two"), "<blockquote><p>line one<br>line two</p></blockquote>")
    // Only a list that starts at 1 ends a paragraph.
    assertEquals(Markdown.html("The total is\n42. That is all."), "<p>The total is<br>42. That is all.</p>")
  }

  property("Markdown L25: each character of a text with no marks of Markdown shows") {
    val words = Vector(
      "alpha",
      "max_steps_per_turn",
      "a_b_c",
      "_",
      "*",
      "~",
      "3.5",
      "(x)",
      "end.",
      "x,y",
      "path/to/file.txt",
      "--long-flag",
      "C++",
      "100%",
      "@user",
      "[x]",
      "https://example.com/a",
      "宽字符"
    )
    // The first word of a line is a letter word, so no line starts a block.
    val lines = Gen.listOfN(12, Gen.oneOf(words)).map(w => ("start" +: w).mkString(" "))
    forAll(Gen.nonEmptyListOf(lines), Gen.oneOf("\n", "\n\n")) { (all, end) =>
      val text = all.mkString(end)
      assertEquals(seen(Markdown.html(text)).replace("\n", ""), text.filterNot(_ == '\n'), text)
    }
  }

  // ── The safety of the characters (OBSERVABILITY.md, 5.7) ──

  /** True for a character that the page may not hold: a control character apart from a line end and a tab, or a mark of
    * the direction of the text.
    */
  private def unsafe(c: Char): Boolean =
    (Character.isISOControl(c) && c != '\n' && c != '\t') || c == '؜' || c == '‎' || c == '‏' ||
      (c >= '‪' && c <= '‮') ||
      (c >= '⁦' && c <= '⁩')

  private def shown(text: String): String =
    text.map(c => if unsafe(c) then f"\\u${c.toInt}%04x" else c.toString).mkString

  test("Markdown L25: no control character and no direction mark of a text reaches the page, in each kind of node") {
    val payloads = Vector(
      "\u001b[31m",
      "\u009b31m",
      "\u0007",
      "a\rb",
      "\u001b]0;title\u0007",
      "\u0000",
      "‮",
      "⁦",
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
      p => s"""```scala\nval x = "$p"\n```""",
      p => s"```x$p\nbody\n```",
      p => s"    indented $p",
      p => s"[link $p](https://x.io/$p)",
      p => s"[link](https://x.io/a$p)",
      p => s"[link](<https://x.io/a$p>)",
      p => s"see https://x.io/a$p ok",
      p => s"<https://x.io/a$p>",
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
    for p <- payloads; c <- carriers do
      val text = c(p)
      Vector(Markdown.html(text), Markdown.inline(text)).foreach { html =>
        assert(!html.exists(unsafe), s"${shown(text)}\n${shown(html)}")
        assertEquals(problems(html), Vector.empty, s"${shown(text)}\n${shown(html)}")
      }
  }

  test("Markdown L25: a direction mark shows as an escape, a control character goes, and a URL with one is no link") {
    assertEquals(Markdown.html("a‮b"), "<p>a\\u202eb</p>")
    assertEquals(Markdown.html("a&#x202E;b"), "<p>a\\u202eb</p>")
    assertEquals(Markdown.html("a\u001b[31mb &#27;[2J"), "<p>a[31mb [2J</p>")
    assertEquals(
      Markdown.html("[x](https://x.io/a‮)"),
      "<p><span class=\"md-link\" title=\"https://x.io/a\\u202e\">x</span></p>"
    )
  }

  test("Markdown L31: a line that starts a block shows its marks as text, and a reference shows its character") {
    assertEquals(Markdown.inline("- item **b**"), "- item <strong>b</strong>")
    assertEquals(Markdown.inline("1. one"), "1. one")
    assertEquals(Markdown.inline("> quote"), "&gt; quote")
    assertEquals(Markdown.inline("```scala"), "```scala")
    assertEquals(Markdown.inline("---"), "---")
    assertEquals(Markdown.inline("<div>"), "&lt;div&gt;")
    assertEquals(Markdown.inline("[1]: https://x.io"), s"[1]: ${a("https://x.io", "https://x.io")}")
    assertEquals(Markdown.inline("Tom &amp; Jerry in src/**/*.scala"), "Tom &amp; Jerry in src/**/*.scala")
    // A line end is a space, so the text stays one paragraph with its inline parts.
    assertEquals(Markdown.inline("**a**\n\n- b"), "<strong>a</strong>  - b")
  }
