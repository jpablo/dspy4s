package dspy4s.harness.inspect

import dspy4s.core.contracts.RuntimeContext
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.harness.{HarnessLimits, Memory, MemoryLine, MemoryLog, NodeId, Secrets, Support}
import dspy4s.harness.guest.{Access, StrategyName}
import dspy4s.harness.host.{
  Catalog, ExchangeFile, FileLines, HarnessProbe, HostSupport, ListedModel, ListedModels, ModelCatalog, ModelEntry,
  ModelPair, ModelSettings, ProbeLink, ProviderFile, ProviderStore, RuntimeLimit, SessionDefaults, SessionFile,
  SessionOverrideStore, WorkMode, catalogRow
}
import dspy4s.harness.host.HostSupport.withRoot
import dspy4s.harness.kernel.*
import dspy4s.harness.sandbox.HostList
import dspy4s.lm.contracts.{ExchangeEnd, ExchangeRequest}
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAllNoShrink
import zio.blocks.schema.Schema
import zio.blocks.schema.json.Json

import java.io.{BufferedReader, IOException, InputStreamReader, PrintStream}
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.{HttpClient, HttpRequest}
import java.net.{Socket, URI, URLEncoder}
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.{Files, Path, StandardOpenOption}
import scala.compiletime.constValueTuple
import scala.deriving.Mirror
import scala.jdk.CollectionConverters.*

import InspectorLaws.*

/** The laws of the inspector (docs/code-harness/OBSERVABILITY.md, 5 and 6: L10 to L15). A root with a journal, its
  * catalog row, an exchange file and a probe journal is the fixture of the laws of the server.
  */
class InspectorLaws extends ScalaCheckSuite:

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  // ── Helpers ──

  private val client = HttpClient.newHttpClient()

  private def send(inspector: Inspector, path: String) =
    client.send(
      HttpRequest.newBuilder(URI.create(inspector.url + path.stripPrefix("/"))).GET().build(),
      BodyHandlers.ofString()
    )

  private def get(inspector: Inspector, path: String): (Int, String) =
    val response = send(inspector, path)
    (response.statusCode(), response.body())

  private def formFields(html: String): Map[String, String] =
    """name="(csrf|revision)" value="([^"]*)"""".r.findAllMatchIn(html).map(m => m.group(1) -> m.group(2)).toMap

  private def post(inspector: Inspector, tab: ConfigTab, form: Map[String, String]) =
    postForm(inspector, tab.formPath, form)

  private def postForm(inspector: Inspector, path: String, form: Map[String, String]) =
    val body    = form.map((key, value) => s"$key=${URLEncoder.encode(value, UTF_8)}").mkString("&")
    val request = HttpRequest.newBuilder(URI.create(inspector.url + path.stripPrefix("/")))
      .header("Content-Type", "application/x-www-form-urlencoded")
      .POST(HttpRequest.BodyPublishers.ofString(body)).build()
    client.send(request, BodyHandlers.ofString())

  /** Runs `body` with an inspector of `root` on a free port. */
  private def serving[A](root: Path)(body: Inspector => A): A =
    val inspector = Inspector.start(root, 0).fold(e => fail(e), identity)
    try body(inspector)
    finally inspector.close()

  // ── L10: only reads ──

  test("Inspect L10: after any request, the files of the root have the same bytes, and no file comes") {
    withRoot { root =>
      val (session, xid) = fixture(root)
      val before         = snapshot(root)
      serving(root) { inspector =>
        val paths = Vector(
          "/",
          "/config",
          "/config/providers",
          "/config/models",
          "/config/prompt",
          "/config/tools",
          "/config/runtime",
          s"/s/${session.value}",
          s"/s/${session.value}/config",
          s"/s/${session.value}/memory",
          s"/s/${session.value}/after/3?size=0",
          s"/raw/${session.value}/journal.jsonl",
          s"/raw/${session.value}/http.jsonl",
          s"/raw/${session.value}/x/$xid/request",
          s"/raw/${session.value}/x/$xid/reply",
          s"/raw/${session.value}/http.jsonl?download=1",
          s"/raw/${session.value}/x/$xid/reply?download=1",
          s"/p/${HarnessProbe.nameOf(probe(session))}",
          "/s/fake-no-session",
          "/raw/..%2F..%2Fetc/journal.jsonl",
          "/nothing"
        )
        paths.foreach(path => get(inspector, path): Unit)
        rawRequest(inspector.port, "POST", s"127.0.0.1:${inspector.port}", "/"): Unit
      }
      assertEquals(snapshot(root).keySet, before.keySet)
      before.foreach((path, bytes) => assert(snapshot(root)(path).sameElements(bytes), s"$path changed"))
    }
  }

  test("Inspect L10: the inspector reads a root that it cannot write, also the rows of its catalog") {
    withRoot { root =>
      val (session, _) = fixture(root)
      // A row of the catalog that the fold of the journal does not give, so the page shows where its row came from.
      val catalog = Catalog.open(Catalog.pathOf(root)).fold(e => fail(e), identity)
      try
        val row = catalog.row(session).getOrElse(fail("the catalog has no row"))
        assertEquals(catalog.put(row.copy(firstMessage = "FAKE-FROM-THE-CATALOG")), Right(()))
      finally catalog.close()
      val all                                    = Files.walk(root).iterator().asScala.toVector
      def mode(path: Path, write: Boolean): Unit =
        val text = (Files.isDirectory(path), write) match
          case (true, true)   => "rwx------"
          case (true, false)  => "r-x------"
          case (false, true)  => "rw-------"
          case (false, false) => "r--------"
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(text)): Unit
      try
        all.foreach(mode(_, write = false))
        serving(root) { inspector =>
          val (_, list) = get(inspector, "/")
          assert(list.contains("FAKE-FROM-THE-CATALOG"), list)
          val (status, page) = get(inspector, s"/s/${session.value}")
          assertEquals(status, 200, page)
          assertEquals(seqsOf(page), turn.indices.map(_.toLong).toVector)
        }
      finally all.foreach(mode(_, write = true))
    }
  }

  // ── L11: the host check ──

  test("Inspect L11: a request with another Host header gets 403 and no data, and a request that is not GET gets 405") {
    withRoot { root =>
      val (session, _) = fixture(root)
      serving(root) { inspector =>
        val port = inspector.port
        val evil = rawRequest(port, "GET", "evil.example", s"/raw/${session.value}/journal.jsonl")
        assert(evil.startsWith("HTTP/1.1 403"), evil)
        assert(!evil.contains(FirstMessage), evil)
        assert(rawRequest(port, "GET", s"localhost:$port", "/").startsWith("HTTP/1.1 200"))
        assert(rawRequest(port, "GET", s"127.0.0.1:$port", "/").startsWith("HTTP/1.1 200"))
        assert(rawRequest(port, "POST", s"127.0.0.1:$port", "/").startsWith("HTTP/1.1 405"))
      }
    }
  }

  test("Inspect L11: a page has a policy of its scripts, with the nonce of its script, and no CORS header") {
    withRoot { root =>
      val (session, _) = fixture(root)
      serving(root) { inspector =>
        val response = send(inspector, s"/s/${session.value}")
        val policy   = response.headers().firstValue("Content-Security-Policy").orElse("")
        val nonce    = "'nonce-([A-Za-z0-9+/=_-]+)'".r.findFirstMatchIn(policy).map(_.group(1))
        assert(nonce.nonEmpty, policy)
        assert(response.body().contains(s"""<script nonce="${nonce.get}">"""), response.body().take(300))
        assert(response.headers().firstValue("Access-Control-Allow-Origin").isEmpty)
      }
    }
  }

  // ── L12 to L14: the views of an entry ──

  property("Inspect L12: the JSON view of a row is the entry of the file, and it decodes to the same entry") {
    forAllNoShrink(Gen.listOfN(12, entry(text))) { entries =>
      withRoot { root =>
        val session = SessionId("fake-session-1")
        journal(root, session, entries.toVector): Unit
        rowsOf(root, session).foreach { row =>
          val shown = EntryViews.json(row)
          assertEquals(EntryCodec.decode(shown).toOption, row.logged.toOption.map(_.entry))
          val stored = Json.parse(row.text).toOption.flatMap(_.fields.collectFirst { case ("entry", v) => v.print })
          assertEquals(Json.parse(shown).toOption.map(_.print), stored)
          assert(row.logged.isRight, row.toString)
        }
      }
    }
  }

  test("Inspect L12: the JSON view of a row that does not decode is its whole text, with its meta") {
    val unknown = """{"seq":3,"meta":{"atMillis":1},"entry":{"FakeFutureCase":{}}}"""
    val known   = SessionFile.Row(3L, true, unknown, Left("fake decode error"))
    assertEquals(EntryViews.json(known), JsonText.pretty(Json.parse(unknown).fold(e => fail(e.toString), identity)))
    val broken = SessionFile.Row(4L, true, """{"seq":4,"entry":""", Left("fake decode error"))
    assertEquals(EntryViews.json(broken), broken.text)
    assert(EntryViews.html(broken).contains(Html.escape(broken.text)))
  }

  property("Inspect L13: the Scala view names the case of each entry and each of its fields") {
    forAllNoShrink(entry(text)) { value =>
      val shown = ScalaText.of(value)
      assert(shown.contains(value.productPrefix), shown)
      value.productElementNames.foreach(name => assert(shown.contains(s"$name = "), s"$name is not in $shown"))
    }
  }

  property("Inspect L13: the Scala view of a row is its entry, and the bar of the row shows its seq and its meta") {
    val sources = Gen.oneOf(
      Gen.oneOf(Source.User, Source.Controller, Source.Harness, Source.Policy),
      Gen.const(Source.Child(SessionId("fake-child-1"))),
      Gen.const(Source.Parent(SessionId("fake-parent-1"), EffectId(4L, 2)))
    )
    val metas =
      for
        at       <- Gen.choose(Start, Start + 86_400_000L)
        source   <- sources
        taint    <- Gen.oneOf(Taint.Trusted, Taint.External)
        required <- Gen.oneOf(true, false)
      yield Meta(at, source, taint, required)
    forAllNoShrink(entry(text), metas, Gen.choose(0L, 9999L)) { (value, meta, seq) =>
      val logged = Logged(seq, meta, value)
      val row    = SessionFile.Row(seq, meta.required, LoggedCodec.encodeToString(logged), Right(logged))
      assertEquals(EntryViews.scala(row), ScalaText.of(value))
      val bar = """(?s)<summary class="line">(.*?)</summary>""".r.findFirstMatchIn(EntryViews.html(row)).map(_.group(1))
        .getOrElse(fail("the row has no bar"))
      assert(bar.contains(s"#$seq<"), bar)
      assert(bar.contains(Html.time(meta.atMillis)), bar)
      assert(bar.contains(s">${meta.source.productPrefix}"), bar)
      meta.source match
        case Source.Child(session)          => assert(bar.contains(session.value), bar)
        case Source.Parent(session, effect) =>
          assert(bar.contains(session.value) && bar.contains(s"call ${effect.cell}.${effect.n}"), bar)
        case _ => ()
      assertEquals(bar.contains(">external<"), meta.taint == Taint.External, bar)
      assertEquals(bar.contains("not required"), !meta.required, bar)
    }
  }

  test("Inspect L13: the generator of the laws gives each case of Entry") {
    val seen = Iterator.continually(entry(text).sample).flatten.take(3000).map(_.productPrefix).toSet
    assertEquals(seen, caseNames[Entry].toSet)
  }

  test("Inspect L13: a string prints as a Scala literal, and a text with a line end as a block") {
    assertEquals(ScalaText.of("a\"b\\c\td"), "\"a\\\"b\\\\c\\td\"")
    assertEquals(ScalaText.of(Some(41L)), "Some(41L)")
    assertEquals(ScalaText.of(Entry.StepStarted(2)), "StepStarted(step = 2)")
    assertEquals(ScalaText.of(Entry.TurnStarted), "TurnStarted")
    assert(ScalaText.of(Entry.StopRequested("line 1\nline 2")).contains("\"\"\"line 1\nline 2\"\"\""))
  }

  test("Inspect: the card of a JobEnded gives the name of the job and its end in the words of the host") {
    def card(end: JobEnd) =
      EntryViews.card(Logged(
        7L,
        Meta(Start, Source.Harness, Taint.Trusted, true),
        Entry.JobEnded(EffectId(12L, 0), end)
      ))
    assertEquals(card(JobEnd.Exited(3)), "<p>The job 12.0 exited with the code 3.</p>")
    assertEquals(card(JobEnd.Stopped), "<p>The job 12.0 stopped.</p>")
  }

  test("Inspect: a ReasoningProved gives the line of PROVIDERS.md 15.2 in its card, its summary and its words") {
    val file = "~/.dspy4s/harness/providers/openai.json"
    Vector(true, false).foreach { wrote =>
      val proof  = ReasoningProof("openai", "gpt-6-luna", ReasoningSign.Tokens(335L), file, wrote)
      val logged = Logged(7L, Meta(Start, Source.Harness, Taint.Trusted, true), Entry.ReasoningProved(proof))
      val card   = EntryViews.card(logged)
      assert(card.startsWith(s"<p>${Html.escape(proof.words)}</p>"), card)
      assert(card.contains(file) && card.contains("a reply had 335 reasoning tokens"), card)
      assertEquals(EntryViews.depth(logged.entry), 1)
      val row = SessionFile.Row(7L, true, "", Right(logged))
      assertEquals(Story.words(row).map(_._1), Some("Native reasoning"))
      assert(Story.words(row).exists(_._2.endsWith(" · " + proof.words)), Story.words(row).toString)
    }
    val written = ReasoningProof("openai", "gpt-6-luna", ReasoningSign.Text, file, wrote = true)
    assertEquals(EntryViews.summary(Entry.ReasoningProved(written)), Html.escape(written.words))
  }

  test("Inspect: an Unparsed gives its parse error in its card, its summary and its words, as a part of a step (9)") {
    val error  = "Missing required output field: text"
    val start  = "Here are <two> cells.\n```scala"
    val logged = Logged(7L, Meta(Start, Source.Harness, Taint.Trusted, true), Entry.Unparsed(error, start))
    val words  = "<p>The reply did not follow the field format, so no cell ran.</p>" +
      s"""<p class="error">${Html.escape(error)}</p>"""
    assertEquals(EntryViews.card(logged), words + s"<pre>${Html.escape(start)}</pre>")
    // A reply with no start, for example an empty reply, has no block for the start.
    assertEquals(EntryViews.card(logged.copy(entry = Entry.Unparsed(error, ""))), words)
    assertEquals(EntryViews.depth(logged.entry), 2)
    assertEquals(EntryViews.summary(logged.entry), Html.escape(s"The reply did not follow the field format · $error"))
    val row = SessionFile.Row(7L, true, "", Right(logged))
    assertEquals(Story.words(row), Some(("Reply not parsed", s"${Html.minute(Start)} · $error")))
  }

  test("Inspect: an Overflowed gives its words in its card, its summary and the story, as a part of a step") {
    // The live check of 2026-12-09 (gap B, CODE_HARNESS_CONTEXT.md, 8.1, rule 8): the story of the session shows an
    // overflow of a policy call, what the estimate learned, and what the step did.
    val facts = OverflowFacts(
      "deepseek/deepseek-chat",
      OverflowLesson.ContextWindow(OverflowCounts(131_072L, 140_000L), 131_072L),
      OverflowResult.CalledAgain,
      "FAKE-ERROR: the request <is> too long"
    )
    val words = "The provider refused a request to deepseek/deepseek-chat as too long: the request had 140,000 " +
      "tokens, and the window has 131,072. The tail of this model now uses a window of at most 131,072 tokens. The " +
      "step sent a smaller request."
    val logged = Logged(7L, Meta(Start, Source.Harness, Taint.Trusted, true), Entry.Overflowed(facts))
    val card   = EntryViews.card(logged)
    assert(card.startsWith(s"<p>${Html.escape(words)}</p>"), card)
    assert(card.contains("deepseek/deepseek-chat") && card.contains("131,072"), card)
    // The text of the error is in the card, escaped.
    assert(card.contains("FAKE-ERROR: the request &lt;is&gt; too long"), card)
    assertEquals(EntryViews.depth(logged.entry), 2)
    // The summary is a line, so it has the start of the words, as each long line.
    assert(EntryViews.summary(logged.entry).startsWith(Html.escape(words.take(150))), EntryViews.summary(logged.entry))
    val row = SessionFile.Row(7L, true, "", Right(logged))
    assertEquals(Story.words(row), Some(("Overflow", s"${Html.minute(Start)} · $words")))
  }

  test("Inspect: a Counted gives its words in its card, its summary and the story, as a part of a step") {
    // CODE_HARNESS_CONTEXT.md, 8.5, invariant I5: the story shows the tokens of each policy request, the estimate of the
    // tail for it, and the part of the estimate from the counts of its pieces.
    val facts = CountFacts("deepseek/deepseek-chat", 41_234L, 40_100L, 35_000L)
    val words = "The request to deepseek/deepseek-chat had 41,234 tokens, and the estimate was 40,100, with 35,000 " +
      "from the counts of its pieces."
    val logged = Logged(7L, Meta(Start, Source.Harness, Taint.Trusted, true), Entry.Counted(facts))
    val card   = EntryViews.card(logged)
    assert(card.startsWith(s"<p>${Html.escape(words)}</p>"), card)
    assert(card.contains("<dt>from the counts</dt><dd>35,000</dd>"), card)
    assertEquals(EntryViews.depth(logged.entry), 2)
    assert(EntryViews.summary(logged.entry).startsWith(Html.escape(words.take(100))), EntryViews.summary(logged.entry))
    val row = SessionFile.Row(7L, true, "", Right(logged))
    assertEquals(Story.words(row), Some(("Tokens", s"${Html.minute(Start)} · $words")))
    // The default locale does not change the numbers of the words: de-DE writes 41.234 for 41,234.
    val before = java.util.Locale.getDefault
    try
      java.util.Locale.setDefault(java.util.Locale.GERMANY)
      assertEquals(facts.words, words)
    finally java.util.Locale.setDefault(before)
  }

  test("Inspect: the card of an Overflowed with a ratio lesson gives the size of the refused request and the ratio") {
    // The decision of 2026-12-10 (CODE_HARNESS_CONTEXT.md, 8.1, rule 8): the measure of the call saw the refused
    // request, so the estimate learned its ratio, and the card shows the characters and the requested tokens.
    val facts = OverflowFacts(
      "deepseek/deepseek-chat",
      OverflowLesson.WindowAndRatio(OverflowCounts(131_072L, 140_000L), 280_350L, 131_072L, 280_350.0 / 140_000),
      OverflowResult.CalledAgain,
      "FAKE-ERROR: the request is too long"
    )
    val words = "The provider refused a request to deepseek/deepseek-chat as too long: the request had 140,000 " +
      "tokens, and the window has 131,072. The tail of this model now uses a window of at most 131,072 tokens, and " +
      "2.00 characters for each token: the refused request had 280,350 characters. The step sent a smaller request."
    val card = EntryViews.card(Logged(7L, Meta(Start, Source.Harness, Taint.Trusted, true), Entry.Overflowed(facts)))
    assert(card.startsWith(s"<p>${Html.escape(words)}</p>"), card)
    assert(card.contains("<dt>refused request</dt><dd>280,350 characters for 140,000 requested tokens</dd>"), card)
    // A lesson with no characters says why the ratio did not change.
    val windowOnly = facts.copy(learned = OverflowLesson.ContextWindow(OverflowCounts(131_072L, 140_000L), 131_072L))
    val other      =
      EntryViews.card(Logged(8L, Meta(Start, Source.Harness, Taint.Trusted, true), Entry.Overflowed(windowOnly)))
    assert(other.contains("<dt>refused request</dt><dd>the measure of the call did not see it</dd>"), other)
    // The default locale does not change the numbers of the words: de-DE writes 2,00 for 2.00.
    val before = java.util.Locale.getDefault
    try
      java.util.Locale.setDefault(java.util.Locale.GERMANY)
      assertEquals(facts.words, words)
    finally java.util.Locale.setDefault(before)
  }

  test("Inspect: the card of an Activated gives the mode, the guard, the limits and the sandbox of the activation") {
    val facts = HostFacts(
      Limits(30_000L, Some(900_000L), 10_000, 300, 600, 4_000, 40_000, 60, 0, 4, 2, Some(TurnLimit.AtMost(8)), None),
      SandboxFacts(Some("Seatbelt"), Vector.empty, Vector("/home/u/.ssh"), Vector(".env"), Vector("PATH"))
    )
    def card(host: Option[HostFacts]) =
      EntryViews.card(Logged(
        0L,
        Meta(Start, Source.Harness, Taint.Trusted, true),
        Entry.Activated(Versions("3.10.0", "1"), Support.config(TurnKind.Chat, 3).copy(host = host))
      ))
    val text = card(Some(facts))
    Vector("mode", "guard", "wall time of a cell", "15 min", "10,000", "summary calls of a turn", "Seatbelt", ".ssh")
      .foreach(part => assert(text.contains(part), s"no $part in $text"))
    assert(card(None).contains("no limits and no sandbox"), card(None))
  }

  test("Inspect L26: the preamble of an Activated card has the colors of Scala") {
    val preamble = "object Preamble:\n  def submit(value: String): Nothing = submitValue(value)\nimport Preamble.*"
    val card     = EntryViews.card(Logged(
      0L,
      Meta(Start, Source.Harness, Taint.Trusted, true),
      Entry.Activated(Versions("3.10.0", "1"), Support.config(TurnKind.Chat, 3).copy(preamble = preamble))
    ))
    val colored = Highlight.sourceHtml(preamble)
    assert(
      colored.startsWith("""<span class="t-keyword">object</span> <span class="t-type">Preamble</span>"""),
      colored
    )
    assert(colored.contains("""<span class="t-keyword">def</span> <span class="t-def">submit</span>"""), colored)
    assert(card.contains(s"<details><summary>The preamble</summary><pre>$colored</pre></details>"), card)
  }

  test("Inspect L14: the escape gives an entity for each of the five marks of HTML") {
    assertEquals(Html.escape("""<a href="x">'&"""), "&lt;a href=&quot;x&quot;&gt;&#39;&amp;")
  }

  property("Inspect L14: for any text in an entry, the card and the row hold no markup from that text") {
    forAllNoShrink(entry(marked)) { value =>
      val logged = Logged(7L, Meta(Start, Source.Harness, Taint.External, required = true), value)
      val row    = SessionFile.Row(7L, true, LoggedCodec.encodeToString(logged), Right(logged))
      val card   = EntryViews.card(logged)
      val html   = EntryViews.html(row)
      assert(!card.contains(Markup) && !card.contains("<i data-m"), card)
      assert(!html.contains(Markup) && !html.contains("<i data-m"), html)
      // The JSON and Scala views escape a quote as \", so only a card that shows the text as it is has its escape.
      val shown = value match
        case Entry.Acted(_, text, _)      => Some(text)
        case Entry.Input(_, text, _, _)   => Some(text)
        case Entry.StopRequested(reason)  => Some(reason)
        case Entry.Observed(output, _, _) => Some(output)
        case _                            => None
      shown.foreach(text => assert(card.contains(Html.escape(text)), card))
    }
  }

  // ── L34: the lines of the Entries view ──

  property(
    "Inspect L34: each row is one line with its seq, time, gap, source, kind and summary, and its views after it"
  ) {
    val gaps  = Gen.oneOf(Gen.choose(0L, 999L), Gen.choose(1_000L, 400_000L))
    val parts = Gen.zip(entry(text), gaps, Gen.oneOf(Source.User, Source.Harness, Source.Policy))
    forAllNoShrink(Gen.listOfN(8, parts)) { all =>
      val times = all.scanLeft(Start)((at, part) => at + part._2).tail.toVector
      val rows  = all.toVector.zip(times).zipWithIndex.map { case (((value, _, source), at), i) =>
        val logged = Logged(i.toLong, Meta(at, source, Taint.Trusted, required = true), value)
        SessionFile.Row(i.toLong, true, LoggedCodec.encodeToString(logged), Right(logged))
      }
      val lines = EntryViews.lines(rows)
      assertEquals(lines.size, rows.size)
      rows.zip(lines).zipWithIndex.foreach { case ((row, html), i) =>
        val logged = row.logged.fold(e => fail(e), identity)
        val kind   = logged.entry.productPrefix
        assert(html.startsWith(s"""<details class="row entry kind-$kind """), html)
        assert(html.contains(s"""id="e${row.seq}""""), html)
        val line = """(?s)<summary class="line">(.*?)</summary>""".r.findFirstMatchIn(html).map(_.group(1))
          .getOrElse(fail(html))
        // The first line has no row before it. Each other line has the time from the row before it, slow from 1 s.
        val gap =
          if i == 0 then """<span class="gap"></span>"""
          else
            val ms = times(i) - times(i - 1)
            s"""<span class="gap${if ms >= 1_000L then " slow" else ""}">${Story.duration(ms)}</span>"""
        val cells = s"""<a class="seq" href="#e${row.seq}">#${row.seq}</a>""" +
          s"""<span class="time">${Html.time(times(i))}</span>$gap""" +
          s"""<span class="src">${logged.meta.source.productPrefix}</span><span class="kind">$kind</span>""" +
          s"""<span class="sum">${EntryViews.summary(logged.entry)}</span>"""
        assert(line.startsWith(cells), s"$cells\n$line")
        // The summary is on one line, and the three views come after the line, behind its click.
        assert(!EntryViews.summary(logged.entry).contains('\n'), line)
        assert(html.contains("""</summary><div class="body">"""), html)
        Vector("v-card", "v-scala", "v-json").foreach(v => assert(html.contains(s"""class="v $v""""), v))
      }
    }
  }

  test("Inspect L34: the summary of an entry gives its main fact on one line, and a step counts from 1") {
    def sum(value: Entry) = EntryViews.summary(value)
    val meta              = Meta(Start, Source.Harness, Taint.Trusted, true)
    assertEquals(sum(Entry.StepStarted(0)), "Step 1")
    assertEquals(EntryViews.card(Logged(3L, meta, Entry.StepStarted(0))), "<h2>Step 1</h2>")
    assertEquals(sum(Entry.TurnStarted), "")
    assertEquals(
      sum(Entry.EffectStarted(EffectId(45L, 0), "exec", Json.Object("command" -> Json.String("ls")))),
      "call 45.0 · exec {&quot;command&quot;:&quot;ls&quot;}"
    )
    assertEquals(sum(Entry.EffectStarted(EffectId(2L, 1), "now", Json.Null)), "call 2.1 · now")
    // The summary cuts the text of the result, and not the words of the call.
    assertEquals(
      sum(Entry.EffectDone(EffectId(45L, 0), EffectResult.Value(Json.Null, "\nfirst\nsecond"))),
      "call 45.0 · first (3 lines)"
    )
    assertEquals(
      sum(Entry.EffectDone(EffectId(1L, 0), EffectResult.Error("no <file>"))),
      "call 1.0 · error: no &lt;file&gt;"
    )
    assertEquals(
      sum(Entry.Observed("\na\nb", CellOutcome.Ok, Map.empty)),
      s"${Html.escape(CellOutcome.Ok.words)} · a (3 lines)"
    )
    assertEquals(sum(Entry.ScopeRecorded("6e4d30c4f9cc0b93fd", false)), "git head 6e4d30c4f9cc · with changes")
    assertEquals(sum(Entry.DerivedRead(DerivationName.Memory, 6L)), "the lines of the memory, build 6")
    val oldRead = """{"DerivedRead":{"derivation":"Memory","build":6}}"""
    assertEquals(EntryCodec.decode(oldRead).toOption, Some(Entry.DerivedRead(DerivationName.Memory, 6L)))
    val read = Entry.DerivedRead(DerivationName.Memory, 6L, Some(Vector("1.0", "0.2")))
    assertEquals(EntryCodec.decode(EntryCodec.encodeToString(read)).toOption, Some(read))
    assertEquals(sum(read), "the lines of the memory, build 6 · 2 memory nodes")
    assertEquals(
      sum(Entry.PromptRecorded(Vector(PromptField("task", "a <b>", Vector(PromptPart(0, 5, Vector("all"))))))),
      "task · 1 part · 5 characters"
    )
    assertEquals(
      sum(Entry.Acted("", "Read **the** file.\nThen stop.", Some("val n = 1\nval m = 2"))),
      Markdown.inline("Read **the** file.") + " (2 lines)" + """ <span class="note">· 2 lines of code</span>"""
    )
    assertEquals(sum(Entry.StopRequested("x" * 300)), "x" * 200 + "…")
  }

  test("Inspect L34: the page has the head of the columns, the lines of the exchanges, and a gap for each new line") {
    withRoot { root =>
      val (session, xid) = fixture(root)
      serving(root) { inspector =>
        val (_, page) = get(inspector, s"/s/${session.value}/entries")
        val head      = page.indexOf(EntryViews.Head)
        assert(head >= 0 && head < page.indexOf("data-seq="), page.take(3000))
        // An HTTP line has the link and the words of the HTTP row of the trajectory, and no raw path.
        val lines = """(?s)<div class="row exchange.*?</div></div>""".r.findAllIn(page).toVector
        assertEquals(lines.size, 2, lines)
        assert(lines.forall(l => l.contains("""<span class="kind">HTTP</span>""") && !l.contains("/raw/")), lines)
        val done = lines.find(_.contains(s"""id="x$xid"""")).getOrElse(fail(lines.toString))
        assert(done.contains(s"""<a class="xref" href="/s/${session.value}/x/$xid" """), done)
        assert(done.contains("POST /v1/chat/completions · 200 · stream"), done)
        assert(lines.exists(l => l.contains(" open\"") && l.contains("no reply yet")), lines)
        // The journal of the fixture has a row each second. The follow gives the gap of its first line from the row
        // before it, and the first row of the journal has no gap.
        val (_, from3) = get(inspector, s"/s/${session.value}/after/3?size=0")
        assert(
          from3.contains(s"""<a class="seq" href="#e4">#4</a><span class="time">${Html.time(Start + 4_000L)}</span>""" +
            """<span class="gap slow">1.0 s</span>"""),
          from3
        )
        val (_, all) = get(inspector, s"/s/${session.value}/after/-1?size=0")
        assert(
          all.contains(s"""<a class="seq" href="#e0">#0</a><span class="time">${Html.time(Start)}</span>""" +
            """<span class="gap"></span>"""),
          all
        )
        // The script puts an exchange before the first entry after the head, opens the line of the address
        // `#e{seq}`, and the button of the folds opens the lines of the Entries view.
        Vector(
          "if (head) head.after(x); else rows.prepend(x);",
          "row.open = true;",
          "window.addEventListener('hashchange', openTarget)",
          "rows.querySelectorAll('details.row')"
        ).foreach(part => assert(page.contains(part), part))
      }
    }
  }

  // ── L35: the turns of the Entries view ──

  test("Inspect L35: the band of a turn has its mark, its message and its numbers, and a turn that runs is running") {
    def band(entries: Vector[Entry], now: Long): String =
      val rows  = logRows(entries)
      val turns = Story.turns(Story.of(rows, Vector.empty, Map.empty))
      EntryViews.lines(rows, None, turns, now)(2)
    val said  = """<span class="said">How many lines does notes.txt have? · </span>"""
    val ended = band(turn, Start)
    assert(ended.startsWith("""<details class="row entry kind-TurnStarted depth-0 src-Harness" id="e2" """), ended)
    assert(
      ended.contains(
        s"""<span class="sum"><span class="mk ok">✓</span>${said}Worked 8.0 s · 2 steps · 1 cell · 1 call</span>"""
      ),
      ended
    )
    // A turn with no TurnEnded runs: the band has the class running, the mark …, and the time up to now.
    val open = band(turn.take(9), Start + 60_000L)
    assert(open.startsWith("""<details class="row entry kind-TurnStarted depth-0 src-Harness running" """), open)
    assert(open.contains(s"""<span class="mk run">…</span>${said}Working 58.0 s · 2 steps"""), open)
    // A turn that failed has the mark ✗. A turn with no Input before it has no message.
    assert(band(turn.updated(10, Entry.TurnEnded(TurnOutcome.Failed("x"))), Start).contains("""mk bad">✗"""))
    val alone = band(turn.updated(1, Entry.StopRequested("x")), Start)
    assert(alone.contains("""<span class="mk ok">✓</span>Worked 8.0 s"""), alone)
    // With no turn, the line of a TurnStarted has no summary.
    assert(EntryViews.lines(logRows(turn))(2).contains("""<span class="sum"></span>"""))
  }

  test("Inspect L35: the Entries view has the controls of the turns, the bands, the fold, and the jumps") {
    withRoot { root =>
      val (session, _) = fixture(root)
      serving(root) { inspector =>
        val (_, page) = get(inspector, s"/s/${session.value}/entries")
        assert(page.contains(Pages.turns), page.take(3000))
        assert(
          page.contains("""<span class="said">How many lines does notes.txt have? · </span>Worked 8.0 s · 2 steps"""),
          page
        )
        // The style numbers the bands and folds the turns. The script tucks the parts of each closed turn, goes to
        // the next or the previous band, opens the turn of a link, and asks for the band of a turn that runs again.
        Vector(
          "#rows{counter-reset:turn}",
          ".row.kind-TurnStarted{counter-increment:turn;",
          """.row.kind-TurnStarted .sum::before{content:"Turn " counter(turn) " · ";""",
          ".line .said{display:none}body.fold-turns .line .said{display:inline}",
          "body.fold-turns .row.tucked,body.fold-turns .row.kind-TurnStarted>.body{display:none}",
          "if (entry && e.classList.contains('kind-TurnEnded')) band = null;",
          "e.classList.toggle('tucked', on && !band.open)",
          "jump(ev.key === ']' ? 1 : -1)",
          "if (band) { band.open = true; tuck(); }",
          "(running ? '&turn=' + running.dataset.seq : '')",
          "fresh.open = old.open;",
          "old.replaceWith(fresh);"
        ).foreach(part => assert(page.contains(part), part))
      }
    }
  }

  test("Inspect L35: the follow gives the band of a turn that runs again when new rows come") {
    withRoot { root =>
      val session = SessionId("fake-session-2")
      journal(root, session, turn.take(9)): Unit
      serving(root) { inspector =>
        val (_, page) = get(inspector, s"/s/${session.value}/entries")
        assert(page.contains("""kind-TurnStarted depth-0 src-Harness running" id="e2""""), page)
        // With no new row, the poll gives no band.
        val (_, quiet) = get(inspector, s"/s/${session.value}/after/8?size=0&turn=2")
        assert(!quiet.contains("""id="band""""), quiet)
        val writer = SessionFile.open(SessionFile.pathOf(root, session), session).fold(e => fail(e), identity)
        try writer.append(
            Vector(9, 10).map(i =>
              Logged(i.toLong, Meta(Start + i * 1000L, Source.Harness, Taint.Trusted, true), turn(i))
            ),
            flush = true
          ).fold(e => fail(e), identity)
        finally writer.close()
        // The end came: the band comes again with its message, the gap from its Input, and no class running.
        val (_, fresh) = get(inspector, s"/s/${session.value}/after/8?size=0&turn=2")
        assert(
          fresh.contains(
            """<div id="band"><details class="row entry kind-TurnStarted depth-0 src-Harness" id="e2" data-seq="2">""" +
              s"""<summary class="line"><a class="seq" href="#e2">#2</a><span class="time">${Html.time(Start +
                  2_000L)}""" +
              """</span><span class="gap slow">1.0 s</span>"""
          ),
          fresh
        )
        assert(
          fresh.contains("""<span class="said">How many lines does notes.txt have? · </span>Worked 8.0 s"""),
          fresh
        )
        assertEquals(seqsOf(fresh), Vector(9L, 10L, 2L))
        // With no turn, or with a turn that the page does not show yet, the fragment has no band.
        val (_, plain) = get(inspector, s"/s/${session.value}/after/8?size=0")
        assertEquals(seqsOf(plain), Vector(9L, 10L))
        val (_, from1) = get(inspector, s"/s/${session.value}/after/1?size=0&turn=2")
        assert(!from1.contains("""id="band""""), from1)
        // A band in the new rows has its message: the read starts at the row of the seq.
        assert(from1.contains("""<span class="said">How many lines does notes.txt have? · </span>"""), from1)
      }
    }
  }

  // ── L15: follow ──

  test("Inspect L15: after/{seq} gives the rows with a greater seq, all of them, in their order") {
    withRoot { root =>
      val (session, _) = fixture(root)
      val count        = rowsOf(root, session).size
      serving(root) { inspector =>
        (-1 to count).foreach { seq =>
          val (status, body) = get(inspector, s"/s/${session.value}/after/$seq?size=0")
          assertEquals(status, 200)
          assertEquals(seqsOf(body), ((seq + 1) until count).map(_.toLong).toVector)
          assert(body.contains("""data-status="Idle""""), body.take(300))
        }
      }
    }
  }

  test("Inspect L15: a reader that follows a journal while a writer appends gets each row once, in order") {
    withRoot { root =>
      val session = SessionId("fake-session-1")
      val path    = SessionFile.pathOf(root, session)
      val writer  = SessionFile.open(path, session).fold(e => fail(e), identity)
      try
        writer.append(
          Vector(Logged(0L, Meta(Start, Source.User, Taint.Trusted, true), Entry.TurnStarted)),
          flush = true
        ).fold(e => fail(e), identity)
        serving(root) { inspector =>
          val thread = Thread.ofPlatform().start { () =>
            (1 until 200).foreach { n =>
              writer.append(
                Vector(Logged(n.toLong, Meta(Start + n, Source.Harness, Taint.Trusted, true), Entry.StepStarted(n))),
                flush = false
              ): Unit
            }
          }
          var seen = Vector(0L)
          // A synchronous test of munit has no time limit, so the loop has its own.
          val deadline = System.nanoTime() + 60_000_000_000L
          while (thread.isAlive || seen.last < 199L) && System.nanoTime() < deadline do
            val (_, body) = get(inspector, s"/s/${session.value}/after/${seen.last}?size=0")
            seen = seen ++ seqsOf(body)
          thread.join()
          assertEquals(seen, (0L until 200L).toVector)
        }
      finally writer.close()
    }
  }

  // ── The pages ──

  // In a live run of 2026-11-16, the page of a session with 502,350 entries filled the heap of 12 GB, and the server
  // closed the connection with no reply and no message.
  test("Inspect: the page of a long session shows only its last 2000 entries, with a note and the raw journal") {
    withRoot { root =>
      val session = SessionId("fake-long-1")
      journal(root, session, turn.take(3) ++ Vector.fill(2_497)(Entry.StepStarted(0))): Unit
      serving(root) { inspector =>
        val (status, body) = get(inspector, s"/s/${session.value}")
        assertEquals(status, 200)
        val seqs = seqsOf(body)
        assertEquals((seqs.size, seqs.lastOption), (2_000, Some(2_499L)))
        assert(body.contains("2000") && body.contains("2500"), body.take(800))
        assert(body.contains(s"/raw/${session.value}/journal.jsonl"), body.take(800))
      }
    }
  }

  test("Inspect: the page of a session shows each exchange after its entry, and an exchange with no reply as open") {
    withRoot { root =>
      val (session, xid) = fixture(root)
      serving(root) { inspector =>
        val (_, page) = get(inspector, s"/s/${session.value}")
        assertEquals(seqsOf(page), rowsOf(root, session).map(_.seq))
        val at   = page.indexOf(s"""id="x$xid"""")
        val step = page.indexOf("""data-seq="3"""")
        val next = page.indexOf("""data-seq="4"""")
        assert(step >= 0 && step < at && at < next, s"$step $at $next")
        assert(raw"""class="row exchange[^"]*\bopen\b[^"]*"""".r.findFirstIn(page).nonEmpty, page)
      }
    }
  }

  test("Inspect: the list of the sessions comes from the catalog, and from the journals with no catalog") {
    withRoot { root =>
      val (session, _) = fixture(root)
      val idle         = SessionId("fake-idle")
      val active       = SessionId("fake-active")
      journal(root, idle, turn.take(1)): Unit
      val activeLog = journal(
        root,
        active,
        turn ++ Vector(
          Entry.Input(RequestId("m2"), "continue", Map.empty, Source.User),
          Entry.TurnStarted
        )
      )
      val catalog = Catalog.open(Catalog.pathOf(root)).fold(fail(_), identity)
      try assertEquals(catalog.put(catalogRow(active)(activeLog).copy(turns = None)), Right(()))
      finally catalog.close()
      val expected: Map[SessionId, Option[Long]] = Map(idle -> Some(0L), session -> Some(1L), active -> Some(2L))
      serving(root) { inspector =>
        val (_, list) = get(inspector, "/")
        assert(list.contains(s"""href="/s/${session.value}""""), list)
        assert(list.contains(s"""href="/config""""), list)
        assert(list.contains(">Turns</th>"), list)
        assertEquals(
          """<td class="turn-count">(\d+)</td>""".r.findAllMatchIn(list).map(_.group(1)).toSet,
          Set("0", "1", "2")
        )
        assertEquals(Store(root).sessions.map(row => row.session -> row.turns).toMap, expected)
        assert(list.contains(FirstMessage), list)
        assert(list.contains(s"""href="/p/${HarnessProbe.nameOf(probe(session))}""""), list)
      }
      Files.delete(Catalog.pathOf(root))
      serving(root) { inspector =>
        val (_, list) = get(inspector, "/")
        assert(list.contains(s"""href="/s/${session.value}""""), list)
        assert(list.contains(FirstMessage), list)
        assertEquals(Store(root).sessions.map(row => row.session -> row.turns).toMap, expected)
      }
    }
  }

  test("Inspect: the memory tree opens saved summaries and source messages without changing the session") {
    withRoot { root =>
      val session = SessionId("fake-memory")
      val input   = "<script>source & text</script>"
      val entries = turn.updated(
        0,
        Entry.Activated(
          Versions("3.10.0", "1"),
          Support.config(TurnKind.Chat, 3).copy(strategy = StrategyName.MemoryTree)
        )
      ) ++ Vector(
        Entry.Input(RequestId("m2"), input, Map.empty, Source.User),
        Entry.TurnStarted,
        Entry.Activated(Versions("3.10.0", "1"), Support.config(TurnKind.Chat, 3).copy(strategy = StrategyName.Window))
      )
      val log     = journal(root, session, entries)
      val memory  = Memory.empty.copy(log = MemoryLog.messages(log))
      val parent  = Memory.key(memory, NodeId(2, 0L)).getOrElse(fail("the fixture has no root"))
      val stale   = Memory.key(memory, NodeId(1, 1L)).getOrElse(fail("the fixture has no child")).copy(digest = "stale")
      val lines   = FileLines.open(SessionFile.pathOf(root, session), session).fold(fail(_), identity)
      val summary = "Stored summary <with markup>"
      try assertEquals(lines.putAll(Vector(parent -> MemoryLine.of(summary), stale -> MemoryLine.of("Stale line"))), 1L)
      finally lines.close()

      val (window, _) = fixture(root)
      val before      = snapshot(root)
      serving(root) { inspector =>
        val sessionPath = s"/s/${session.value}"
        val path        = s"$sessionPath/memory"
        assert(get(inspector, sessionPath)._2.contains(s"""href="$path""""))
        val (rootStatus, tree) = get(inspector, path)
        assertEquals(rootStatus, 200, tree)
        assert(tree.contains("now uses the Window context strategy"), tree)
        assert(tree.contains("4 messages") && tree.contains("Saved build 1"), tree)
        assert(tree.contains(Html.escape(summary)) && tree.contains(s"""href="$path/2.0""""), tree)

        val (branchStatus, branch) = get(inspector, s"$path/2.0")
        assertEquals(branchStatus, 200, branch)
        assert(branch.contains("Messages 1–4") && branch.contains("Journal entries #1–#11"), branch)
        assert(branch.contains(s"""href="$path/1.0"""") && branch.contains(s"""href="$path/1.1""""), branch)
        assert(branch.contains("No saved summary") && !branch.contains("Stale line"), branch)

        val (leafStatus, leaf) = get(inspector, s"$path/0.3")
        assertEquals(leafStatus, 200, leaf)
        assert(leaf.contains(Html.escape(input)) && leaf.contains("Journal entry #11"), leaf)
        assert(leaf.contains(s"""href="$path/1.1">Parent"""), leaf)
        assertEquals(get(inspector, s"$path/2.1")._1, 404)
        assertEquals(get(inspector, s"$path/invalid")._1, 404)
        assert(get(inspector, s"/s/${window.value}/memory")._2.contains("uses the Window context strategy"))
      }
      val after = snapshot(root)
      assertEquals(after.keySet, before.keySet)
      before.foreach((file, bytes) => assert(after(file).sameElements(bytes), s"$file changed"))
    }
  }

  test("Inspect: the session configuration shows journal settings and saves only session overrides") {
    withRoot { root =>
      val id      = SessionId("session-config")
      val choice  = ModelChoice("newer-model", Map("reasoning_effort" -> Json.String("low")), "fixture")
      val entry   = Entry.Activated(Versions("3.10.0", "1"), HostSupport.config())
      val changes = Vector(Entry.ModelChanged(choice), Entry.GoalChanged("Latest goal."))
      // The strategy of the configuration is Window, so the page must show the strategy of the change.
      val strategy = Entry.StrategyChanged(StrategyName.MemoryTree)
      journal(root, id, (entry +: changes) :+ strategy): Unit
      val before    = Files.readAllBytes(SessionFile.pathOf(root, id))
      val home      = root.resolve("home")
      val providers = ProviderStore.of(home)
      val catalog   = ModelCatalog(Map("fixture" -> ProviderFile(
        "https://fixture.test/v1",
        models = Map("override" -> ModelEntry(enabled = true))
      )))
      assertEquals(providers.save(ModelCatalog(), catalog), Right(()))
      val inspector = Inspector.start(root, 0, home).fold(fail(_), identity)
      try
        val path           = SessionConfigPage.path(id)
        val (status, page) = get(inspector, path)
        assertEquals(status, 200)
        assert(page.contains("fixture/newer-model") && page.contains("Latest goal."), page)
        assert(page.contains("<dt>Host execution</dt><dd>Off</dd>"), page)
        assert(page.contains("Use session strategy (Memory tree)"), page)
        assert(get(inspector, s"/s/${id.value}")._2.contains(s"""href="$path">Configuration"""))
        val defaults = RuntimeLimit.values.map(limit => limit.key -> "").toMap
        val form     = formFields(page) ++ defaults ++ Map(
          "model"        -> "fixture/override",
          "strategy"     -> "MemoryTree",
          "exchanges"    -> "off",
          "instructions" -> "Session prompt <tag>",
          "options"      -> """{"temperature":0.2}""",
          "wall"         -> "",
          "unattended"   -> "0",
          "steps"        -> "5",
          "shell"        -> "None"
        )
        assertEquals(postForm(inspector, path, form - "csrf").statusCode(), 403)
        assertEquals(postForm(inspector, path, form.updated("steps", "-1")).statusCode(), 400)
        val saved = postForm(inspector, path, form)
        assertEquals(saved.statusCode(), 303)
        assertEquals(postForm(inspector, path, form).statusCode(), 400)
        val pending = get(inspector, saved.headers().firstValue("Location").orElse(""))._2
        assert(pending.contains("will take effect when this session opens again"), pending)
        assert(pending.contains("fixture/newer-model") && pending.contains("Session prompt &lt;tag&gt;"), pending)
        val pref = SessionOverrideStore(root).read(id).fold(fail(_), identity).value
        assertEquals(pref.model, Some(ModelPair("fixture", "override")))
        assertEquals(pref.limits, Map("steps" -> 5))
        assertEquals(pref.access.shell, Access.None)
        assertEquals(pref.unattendedTurns, Some(0))
        assertEquals(providers.read()._1, catalog)
        assert(Files.readAllBytes(SessionFile.pathOf(root, id)).sameElements(before))
        assertEquals(get(inspector, "/s/missing/config")._1, 404)
      finally inspector.close()
    }
  }

  test("Inspect: the session configuration shows host execution from the last activation") {
    withRoot { root =>
      val id       = SessionId("host-exec-config")
      val home     = root.resolve("home")
      val config   = HostSupport.config()
      val versions = Versions("3.10.0", "1")
      val limits   = HarnessLimits()
      val facts    = limits.facts(None, HostList.empty, home, config.env)
      val settings = ActivationSettings(limits.viewChars, None, false, "", hostExec = true)
      val enabled  = config.copy(host = Some(facts.copy(settings = Some(settings))))
      journal(root, id, Vector(Entry.Activated(versions, config), Entry.Activated(versions, enabled))): Unit
      val inspector = Inspector.start(root, 0, home).fold(fail(_), identity)
      try
        val (status, page) = get(inspector, SessionConfigPage.path(id))
        assertEquals(status, 200)
        assert(page.contains("<dt>Host execution</dt><dd>On</dd>"), page)
      finally inspector.close()
    }
  }

  test("Inspect: configuration reads the CLI files and saves defaults through a protected form") {
    withRoot { root =>
      val home      = root.resolve("home")
      val providers = ProviderStore.of(home)
      val initial   = ModelPair("test", "starter")
      val selected  = ModelPair("test", "team/model+special")
      val file      = ProviderFile(
        "https://private-user:private-pass@example.test/v1?token=private-query",
        key = Some("private-key"),
        headers = Map("X-Token" -> "private-header"),
        models = Map(
          initial.model  -> ModelEntry(enabled = true),
          selected.model -> ModelEntry(enabled = true, nativeReasoning = Some(true), window = Some(24_000)),
          "disabled"     -> ModelEntry()
        )
      )
      val listed  = Map("test" -> ListedModels(Start, Vector(ListedModel(selected.model, Some(6_000), Vector("high")))))
      val other   = ProviderFile("https://other.test/v1", models = Map(selected.fullName -> ModelEntry(enabled = true)))
      val catalog = ModelCatalog(Map("test" -> file, "other" -> other), listed, ModelSettings(Some(initial)))
      assertEquals(providers.save(ModelCatalog(), catalog), Right(()))
      val inspector = Inspector.start(root, 0, home).fold(fail(_), identity)
      try
        val defaults = send(inspector, "/config")
        assert(defaults.headers().firstValue("Content-Security-Policy").orElse("").contains("form-action 'self'"))
        assert(defaults.body().contains(s"""value="${initial.fullName}" selected"""))
        val providersPage = get(inspector, "/config/providers")._2
        assert(providersPage.contains("https://example.test"), providersPage)
        assert(!providersPage.contains("private-"), "The Providers page exposed a credential.")
        val models = get(inspector, "/config/models")._2
        assert(models.contains(selected.fullName) && models.contains("24,000"), models)
        assert(models.contains(">low<") && models.contains(">high<") && models.contains(">Disabled<"), models)
        val prompt = get(inspector, "/config/prompt")._2
        assert(prompt.contains("Work with the person in the folder of the session") && prompt.contains("apiReference"))
        assert(prompt.contains("Help the person manage work sessions") && prompt.contains("Full system message"))
        assert(get(inspector, "/config/tools")._2.contains("<code>api.exec</code>"))
        assertEquals(get(inspector, "/config/unknown")._1, 404)

        val fields = formFields(defaults.body())
        val valid  = fields ++
          Map("model" -> selected.fullName, "mode" -> "read-only", "wall" -> "0", "unattended" -> "3")
        def save(form: Map[String, String]) = post(inspector, ConfigTab.Defaults, form)

        assertEquals(save(valid - "csrf").statusCode(), 403)
        assertEquals(save(valid.updated("model", "test/disabled")).statusCode(), 400)
        assertEquals(save(valid.updated("wall", "-1")).statusCode(), 400)
        assertEquals(providers.read()._1.settings, catalog.settings)
        val saved = save(valid)
        assertEquals(saved.statusCode(), 303)
        assertEquals(saved.headers().firstValue("Location").orElse(""), "/config?saved=1")
        val expected = ModelSettings(Some(selected), SessionDefaults(WorkMode.ReadOnly, false, Some(0), Some(3)))
        assertEquals(providers.read()._1.settings, expected)
        assertEquals(save(valid.updated("model", initial.fullName)).statusCode(), 400)
        assertEquals(providers.read()._1.settings, expected)
        assert(get(inspector, "/config?saved=1")._2.contains("Saved harness defaults."))
        val runtime = get(inspector, "/config/runtime")._2
        assert(runtime.contains("<td>Files</td><td>Read</td>") && runtime.contains("Read-only files"), runtime)
        assert(runtime.contains("<td>Host execution</td><td>Off by default</td><td>Off</td><td>Off</td>"), runtime)
        assert(runtime.contains("<code>--host-exec</code>") && runtime.contains("<code>/allow N once</code>"), runtime)
        val tools = get(inspector, "/config/tools")._2
        assert(!tools.contains("<code>api.exec</code>"))
        assert(tools.contains("<code>api.read</code>"))
      finally inspector.close()
    }
  }

  test("Inspect: provider and model forms keep credentials private and reject stale edits") {
    withRoot { root =>
      val home      = root.resolve("home")
      val store     = ProviderStore.of(home)
      val inspector = Inspector.start(root, 0, home).fold(fail(_), identity)
      try
        val providers = ConfigTab.Providers
        val models    = ConfigTab.Models
        val add       = formFields(get(inspector, "/config/providers?add=1")._2)
        val provider  = Map("action" -> "provider", "provider" -> "test", "enabled" -> "on")
        val endpoint  = "https://test.example/v1?token=private-token"
        val created   = post(
          inspector,
          providers,
          add ++ provider ++ Map(
            "create" -> "1",
            "url"    -> endpoint,
            "auth"   -> "key",
            "key"    -> "private-credential"
          )
        )
        assertEquals(created.statusCode(), 303)
        val path = created.headers().firstValue("Location").orElse("")
        val page = get(inspector, path)._2
        assert(page.contains("https://test.example") && !page.contains("private-"), page)
        assertEquals(store.read()._1.providers("test").url, endpoint)
        assertEquals(store.read()._1.providers("test").key, Some("private-credential"))
        val edit   = formFields(page)
        val stale  = store.read()._1
        val header = Map(
          "action"      -> "header",
          "provider"    -> "test",
          "header"      -> "X-Token",
          "source"      -> "value",
          "headerValue" -> "private-header"
        )
        assertEquals(post(inspector, providers, edit ++ header).statusCode(), 303)
        assertEquals(post(inspector, providers, edit ++ provider + ("auth" -> "clear")).statusCode(), 400)
        assert(store.save(stale, stale.withUrl("test", "https://new.example/v1").fold(fail(_), identity)).isLeft)
        assertEquals(store.read()._1.providers("test").headers.get("X-Token"), Some("private-header"))
        val updated = get(inspector, path)._2
        assert(updated.contains("X-Token") && !updated.contains("private-"), updated)
        val change = formFields(updated) ++ provider ++ Map(
          "auth"   -> "env",
          "keyEnv" -> "TEST_PROVIDER_KEY",
          "url"    -> "https://new.example/v1"
        )
        assertEquals(post(inspector, providers, change).statusCode(), 303)
        val configured = store.read()._1.providers("test")
        assertEquals(configured.url, "https://new.example/v1")
        assertEquals(configured.key, None)
        assertEquals(configured.keyEnv, Some("TEST_PROVIDER_KEY"))

        val modelForm = formFields(get(inspector, "/config/models?add=1")._2)
        val model     = "team/model+special"
        val input     = Map(
          "provider" -> "test",
          "model"    -> model,
          "enabled"  -> "on",
          "window"   -> "32000",
          "native"   -> "yes",
          "options"  -> """{"reasoning_effort":"high"}""",
          "summary"  -> "{}"
        )
        assertEquals(
          post(inspector, models, modelForm ++ input ++ Map("create" -> "1", "options" -> "[]")).statusCode(),
          400
        )
        val saved = post(inspector, models, modelForm ++ input + ("create" -> "1"))
        assertEquals(saved.statusCode(), 303)
        val pair  = ModelPair("test", model)
        val entry = store.read()._1.entry(pair).getOrElse(fail("The model was not saved."))
        assertEquals(entry.window, Some(32_000L))
        assertEquals(entry.nativeReasoning, Some(true))
        assertEquals(entry.options(ModelCatalog.EffortKey).print, Json.String("high").print)
        assertEquals(entry.summaryOptions.map(_.size), Some(0))
        val modelPath = saved.headers().firstValue("Location").orElse("")
        val editor    = get(inspector, modelPath)._2
        assert(editor.contains("Save model") && editor.contains(model))
        assert(store.updateSettings(_.withDefault(pair.fullName).map(_.settings)).isRight)
        assertEquals(post(inspector, models, formFields(editor) ++ (input - "enabled")).statusCode(), 400)
        assertEquals(store.read()._1.startModel, Some(pair))
      finally inspector.close()
    }
  }

  test("Inspect: prompt, capability and runtime forms save independent launch settings") {
    withRoot { root =>
      val home      = root.resolve("home")
      val store     = ProviderStore.of(home)
      val inspector = Inspector.start(root, 0, home).fold(fail(_), identity)
      try
        def form(tab: ConfigTab) = formFields(get(inspector, tab.path)._2)
        val prompt               = "Test the work prompt with </textarea> in its text."
        val instructions         = Map("work" -> prompt, "controller" -> "Test the controller prompt.")
        assertEquals(post(inspector, ConfigTab.Prompt, form(ConfigTab.Prompt) ++ instructions).statusCode(), 303)
        val preview = get(inspector, ConfigTab.Prompt.path)._2
        assert(preview.contains(Html.escape(prompt)) && !preview.contains(prompt), preview)
        val capabilities = Map("files" -> "Read", "shell" -> "None", "llm" -> "None", "store" -> "Full")
        assertEquals(post(inspector, ConfigTab.Tools, form(ConfigTab.Tools) ++ capabilities).statusCode(), 303)
        val tools = get(inspector, ConfigTab.Tools.path)._2
        assert(!tools.contains("<code>api.exec</code>"))
        val limits  = RuntimeLimit.values.map(limit => limit.key -> "").toMap
        val runtime = form(ConfigTab.Runtime) ++ limits ++ Map(
          "strategy"  -> "Window",
          "steps"     -> "4",
          "viewChars" -> "24000",
          "exchanges" -> "off"
        )
        assertEquals(post(inspector, ConfigTab.Runtime, runtime.updated("steps", "0")).statusCode(), 400)
        assertEquals(post(inspector, ConfigTab.Runtime, runtime).statusCode(), 303)
        val settings = store.read()._1.settings.session
        assertEquals(settings.workPrompt, prompt)
        assertEquals(settings.controllerPrompt, instructions("controller"))
        assertEquals(settings.workCapabilities.files, Access.Read)
        assertEquals(settings.workCapabilities.shell, Access.None)
        assertEquals(settings.workStrategy, StrategyName.Window)
        assertEquals(settings.limits.steps, 4)
        assertEquals(settings.limits.viewChars, 24_000)
        assert(!settings.exchangesEnabled(Map.empty))
        val startup = form(ConfigTab.Runtime) + ("action" -> "startup")
        assertEquals(post(inspector, ConfigTab.Runtime, startup + ("startup" -> "on")).statusCode(), 303)
        assert(Inspector.autoStart(root))
        assertEquals(post(inspector, ConfigTab.Runtime, startup).statusCode(), 303)
        assert(!Inspector.autoStart(root))
        assertEquals(store.read()._1.settings.session, settings)
        assertEquals(
          post(inspector, ConfigTab.Prompt, form(ConfigTab.Prompt) ++ instructions.updated("work", "")).statusCode(),
          303
        )
        assertEquals(store.read()._1.settings.session, settings.copy(workInstructions = None))
      finally inspector.close()
    }
  }

  test("Inspect: the raw paths give the rows of the journal, the exchange file, and the bodies of an exchange") {
    withRoot { root =>
      val (session, xid) = fixture(root)
      serving(root) { inspector =>
        val (_, journalText) = get(inspector, s"/raw/${session.value}/journal.jsonl")
        val rows             = journalText.linesIterator.filter(_.nonEmpty).toVector
        assertEquals(rows.size, rowsOf(root, session).size)
        rows.zip(rowsOf(root, session)).foreach { (line, row) =>
          val json = Json.parse(line).fold(e => fail(s"$e: $line"), identity)
          assertEquals(json.fields.collectFirst { case ("seq", Json.Number(n)) => n.toLong }, Some(row.seq))
          val entryText = json.fields.collectFirst { case ("entry", value) => value.print }.getOrElse("")
          assertEquals(LoggedCodec.decode(entryText).toOption, row.logged.toOption)
        }
        val (_, file) = get(inspector, s"/raw/${session.value}/http.jsonl")
        assertEquals(file, Files.readString(ExchangeFile.pathOf(root, session), UTF_8))
        assertEquals(get(inspector, s"/raw/${session.value}/x/$xid/request"), (200, RequestBody))
        assertEquals(get(inspector, s"/raw/${session.value}/x/$xid/reply")._2, "data: {\"a\":1}\n\ndata: [DONE]")
        assertEquals(get(inspector, s"/raw/${session.value}/x/fake-none/request")._1, 404)
        assertEquals(get(inspector, "/raw/..%2F..%2Fetc/journal.jsonl")._1, 404)
      }
    }
  }

  // On 2026-11-19 the raw journal of a session with 502,180 entries (158 MB) took an RSS of 2.5 GB, because the route
  // put all its rows in one text before it sent the first byte.
  test("Inspect: the raw journal and the exchange file go as a chunked reply, with each byte as before") {
    withRoot { root =>
      val (session, _) = fixture(root)
      serving(root) { inspector =>
        Vector(s"/raw/${session.value}/journal.jsonl", s"/raw/${session.value}/http.jsonl").foreach { path =>
          val head = rawRequest(inspector.port, "GET", s"127.0.0.1:${inspector.port}", path)
            .linesIterator.takeWhile(_.nonEmpty).toVector
          assert(head.headOption.exists(_.startsWith("HTTP/1.1 200")), head.mkString("\n"))
          val names = head.drop(1).map(_.toLowerCase)
          assert(names.contains("transfer-encoding: chunked"), head.mkString("\n"))
          assert(!names.exists(_.startsWith("content-length:")), head.mkString("\n"))
        }
        val (_, file) = get(inspector, s"/raw/${session.value}/http.jsonl")
        assertEquals(file, Files.readString(ExchangeFile.pathOf(root, session), UTF_8))
        val (_, journalText) = get(inspector, s"/raw/${session.value}/journal.jsonl")
        assert(journalText.endsWith("\n"), journalText.takeRight(80))
        assert(journalText.linesIterator.forall(l => Json.parse(l).toOption.isDefined), journalText.take(400))
        assertEquals(journalText.linesIterator.size, rowsOf(root, session).size)
      }
    }
  }

  // A client must not take a part of the journal for the whole journal.
  test("Inspect: a read of the raw journal that fails after the headers gives a reply with no last chunk") {
    withRoot { root =>
      val session = SessionId("fake-session-2")
      val path    = SessionFile.pathOf(root, session)
      val file    = SessionFile.open(path, session).fold(e => fail(e), identity)
      val log     = Support.logOf(
        1000L,
        (0 until 3000).map(i => Entry.Input(RequestId(s"r$i"), s"FAKE $i", Map.empty, Source.User))*
      )
      try assertEquals(file.append(log, flush = true), Right(()))
      finally file.close()
      // A page in the middle of the file with no valid header. The open does not read it, and the read fails at it.
      val pages   = Files.size(path) / 4096
      val channel = FileChannel.open(path, StandardOpenOption.WRITE)
      try channel.write(ByteBuffer.wrap(Array.fill[Byte](4096)(-1)), pages / 2 * 4096): Unit
      finally channel.close()
      serving(root) { inspector =>
        val raw  = s"/raw/${session.value}/journal.jsonl"
        val head = rawRequest(inspector.port, "GET", s"127.0.0.1:${inspector.port}", raw).linesIterator.toVector
        assert(head.headOption.exists(_.startsWith("HTTP/1.1 200")), head.take(12).mkString("\n"))
        assert(head.map(_.toLowerCase).contains("transfer-encoding: chunked"), head.take(12).mkString("\n"))
        intercept[IOException](send(inspector, raw)): Unit
      }
    }
  }

  test("Inspect L17: a browser shows each raw path as text, and download=1 saves it with the name of the item") {
    withRoot { root =>
      val (session, xid) = fixture(root)
      serving(root) { inspector =>
        val raw   = s"/raw/${session.value}"
        val items = Vector(
          s"$raw/journal.jsonl"  -> ("text/plain", s"${session.value}.journal.jsonl"),
          s"$raw/http.jsonl"     -> ("text/plain", s"${session.value}.http.jsonl"),
          s"$raw/x/$xid/request" -> ("application/json", s"$xid.request.json"),
          s"$raw/x/$xid/reply"   -> ("text/plain", s"$xid.reply.txt")
        )
        items.foreach { case (path, (kind, name)) =>
          val shown = send(inspector, path)
          assertEquals(shown.statusCode(), 200, path)
          assertEquals(shown.headers().firstValue("Content-Type").orElse(""), s"$kind; charset=utf-8", path)
          assert(shown.headers().firstValue("Content-Disposition").isEmpty, path)
          val saved = send(inspector, s"$path?download=1")
          assertEquals(saved.body(), shown.body(), path)
          assertEquals(saved.headers().firstValue("Content-Type").orElse(""), s"$kind; charset=utf-8", path)
          assertEquals(
            saved.headers().firstValue("Content-Disposition").orElse(""),
            s"""attachment; filename="$name"""",
            path
          )
        }
        val (_, page) = get(inspector, s"/s/${session.value}")
        assert(page.contains(s"""href="$raw/journal.jsonl?download=1""""), page)
        assert(page.contains(s"""href="$raw/http.jsonl?download=1""""), page)
        val (_, exchange) = get(inspector, s"/s/${session.value}/x/$xid")
        assert(exchange.contains(s"""href="$raw/x/$xid/request?download=1""""), exchange)
        assert(exchange.contains(s"""href="$raw/x/$xid/reply?download=1""""), exchange)
        // An exchange id comes from the file, so the name keeps only safe characters.
        val file  = ExchangeFile.pathOf(root, session)
        val first = Files.readAllLines(file, UTF_8).asScala.head
        Files.writeString(file, first.replace(xid, "fake;id%41") + "\n", UTF_8, StandardOpenOption.APPEND): Unit
        val odd = send(inspector, s"$raw/x/fake;id%41/request?download=1")
        assertEquals(odd.statusCode(), 200)
        assertEquals(
          odd.headers().firstValue("Content-Disposition").orElse(""),
          """attachment; filename="fake_id_41.request.json""""
        )
      }
    }
  }

  test("Inspect: the page of a probe shows its journal") {
    withRoot { root =>
      val (session, _) = fixture(root)
      serving(root) { inspector =>
        val (status, page) = get(inspector, s"/p/${HarnessProbe.nameOf(probe(session))}")
        assertEquals(status, 200)
        assert(page.contains("the fake question of the probe"), page)
      }
    }
  }

  // ── The inspector of a client (5.6) ──

  /** The status of a GET of `url`. */
  private def statusOf(url: String): Int =
    client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), BodyHandlers.discarding()).statusCode()

  /** True when no process listens on `port` of 127.0.0.1. */
  private def refused(port: Int): Boolean =
    scala.util.Try(Socket("127.0.0.1", port).close()).isFailure

  test("Inspect: /root gives the real path of the root, so a client can find the inspector of its root") {
    withRoot { root =>
      fixture(root): Unit
      // Another path of the same folder gives the same text.
      serving(root.resolve("."))(inspector => assertEquals(get(inspector, "/root"), (200, root.toRealPath().toString)))
    }
  }

  test("Inspect: serve starts the inspector on the port that it gets, its link opens a session, and close frees it") {
    withRoot { root =>
      val (session, _) = fixture(root)
      val port         = freePort()
      val served       = Inspector.serve(root, port).fold(e => fail(e), identity)
      try
        assert(served.owned, "serve did not start an inspector on a free port")
        assertEquals(served.port, port)
        assertEquals(served.link(session), s"http://127.0.0.1:$port/s/${session.value}")
        assertEquals(statusOf(served.link(session)), 200)
      finally served.close()
      assert(refused(port), "the port stays open after the close")
    }
  }

  test("Inspect: serve gives the inspector of another client of the same root, and its close leaves that inspector") {
    withRoot { root =>
      val (session, _) = fixture(root)
      serving(root) { other =>
        val served = Inspector.serve(root, other.port).fold(e => fail(e), identity)
        assert(!served.owned, "serve started a second inspector for the same root")
        assertEquals(served.port, other.port)
        assertEquals(statusOf(served.link(session)), 200)
        served.close()
        assertEquals(get(other, "/")._1, 200)
      }
    }
  }

  test("Inspect: serve takes a free port when another program or the inspector of another root has the port") {
    withRoot { root =>
      val (session, _) = fixture(root)
      // A program that accepts connections and never answers.
      val socket = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
      try
        val served = Inspector.serve(root, socket.getLocalPort).fold(e => fail(e), identity)
        try
          assert(served.owned && served.port != socket.getLocalPort, s"port ${served.port}")
          assertEquals(statusOf(served.link(session)), 200)
        finally served.close()
      finally socket.close()
      withRoot { otherRoot =>
        serving(otherRoot) { other =>
          val served = Inspector.serve(root, other.port).fold(e => fail(e), identity)
          try
            assert(served.owned && served.port != other.port, s"port ${served.port}")
            assertEquals(statusOf(served.link(session)), 200)
          finally served.close()
        }
      }
    }
  }

object InspectorLaws:

  /** A port of 127.0.0.1 that no process holds now. */
  def freePort(): Int =
    val socket = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
    try socket.getLocalPort
    finally socket.close()

  val Start: Long = 1_762_950_000_000L

  val FirstMessage = "How many lines does notes.txt have?"

  val RequestBody = """{"model":"fake-model","messages":[{"role":"user","content":"x"}]}"""

  /** A text with markup, for the law of the escape. */
  val Markup = """<i data-m="1">'&"""

  val LoggedCodec = summon[Schema[Logged]].jsonCodec

  val EntryCodec = summon[Schema[Entry]].jsonCodec

  inline def caseNames[T](using m: Mirror.SumOf[T]): List[String] =
    constValueTuple[m.MirroredElemLabels].toList.map(_.toString)

  def probe(session: SessionId): ProbeLink = ProbeLink(session, EffectId(5L, 0))

  /** The entries of a short turn: a cell that reads a file, and a reply. */
  val turn: Vector[Entry] = Vector(
    Entry.Activated(Versions("3.10.0", "1"), Support.config(TurnKind.Chat, 3)),
    Entry.Input(RequestId("m1"), FirstMessage, Map.empty, Source.User),
    Entry.TurnStarted,
    Entry.StepStarted(1),
    Entry.Acted("I read the file.", "Reading notes.txt.", Some("""val n = api.read("notes.txt").linesIterator.size""")),
    Entry.EffectStarted(EffectId(1L, 0), "read", Json.Object("path" -> Json.String("notes.txt"))),
    Entry.EffectDone(EffectId(1L, 0), EffectResult.Value(Json.String("note 1\nnote 2"), "2 lines")),
    Entry.Observed("val n: Int = 42", CellOutcome.Ok, Map.empty),
    Entry.StepStarted(2),
    Entry.Acted("Done.", "notes.txt has 42 lines.", None),
    Entry.TurnEnded(TurnOutcome.Replied("notes.txt has 42 lines."))
  )

  /** Writes a journal of `entries` for `session` under `root`, and gives its rows. */
  def journal(root: Path, session: SessionId, entries: Vector[Entry]): Vector[Logged] =
    val logged = entries.zipWithIndex.map { (value, i) =>
      Logged(i.toLong, Meta(Start + i * 1000L, Source.Harness, Taint.Trusted, required = true), value)
    }
    val file = SessionFile.open(SessionFile.pathOf(root, session), session).fold(e => throw AssertionError(e), identity)
    try file.append(logged, flush = true).fold(e => throw AssertionError(e), identity)
    finally file.close()
    logged

  /** The root of the laws of the server: the journal of `turn` with its catalog row, an exchange file with a complete
    * exchange after the `StepStarted` of `seq` 3 and an open one after the last entry, and the journal of a probe. It
    * gives the session and the id of the complete exchange.
    */
  def fixture(root: Path): (SessionId, String) =
    val session = SessionId("fake-session-1")
    val logged  = journal(root, session, turn)
    val catalog = Catalog.open(Catalog.pathOf(root)).fold(e => throw AssertionError(e), identity)
    try catalog.put(catalogRow(session)(logged)).fold(e => throw AssertionError(e), identity)
    finally catalog.close()
    given RuntimeContext = RuntimeContext()
    val first            = ExchangeFile(root, session, () => 3L, Secrets.none)
    val record           =
      first.start(ExchangeRequest("http://test.invalid/v1/chat/completions", Map.empty, RequestBody, stream = true))
    record.replied(200, Map("content-type" -> "text/event-stream"))
    Vector("data: {\"a\":1}", "", "data: [DONE]").foreach(record.line)
    record.end(ExchangeEnd.Closed)
    ExchangeFile(root, session, () => 10L, Secrets.none)
      .start(ExchangeRequest("http://test.invalid/v1/chat/completions", Map.empty, "{}", stream = false)): Unit
    val link   = probe(session)
    val probed = SessionFile.open(HarnessProbe.pathOf(root, link), SessionId("fake-probe-1"))
      .fold(e => throw AssertionError(e), identity)
    try probed.append(
        Vector(Logged(
          0L,
          Meta(Start, Source.User, Taint.Trusted, true),
          Entry.Input(RequestId("p1"), "the fake question of the probe", Map.empty, Source.User)
        )),
        flush = true
      ).fold(e => throw AssertionError(e), identity)
    finally probed.close()
    val xid = linesOf(ExchangeFile.pathOf(root, session)).head.fields.collectFirst { case ("id", Json.String(id)) =>
      id
    }
    (session, xid.getOrElse(throw AssertionError("the exchange file has no id")))

  def linesOf(path: Path): Vector[Json] =
    Files.readAllLines(path, UTF_8).asScala.toVector.filter(_.nonEmpty).map(l =>
      Json.parse(l).fold(e => throw AssertionError(e), identity)
    )

  /** The rows of `entries`, as a journal holds them: the `seq` from 0, a row each second from `Start`. */
  def logRows(entries: Vector[Entry]): Vector[SessionFile.Row] =
    entries.zipWithIndex.map { (value, i) =>
      val logged = Logged(i.toLong, Meta(Start + i * 1000L, Source.Harness, Taint.Trusted, required = true), value)
      SessionFile.Row(i.toLong, true, LoggedCodec.encodeToString(logged), Right(logged))
    }

  def rowsOf(root: Path, session: SessionId): Vector[SessionFile.Row] =
    val file =
      SessionFile.readOnly(SessionFile.pathOf(root, session), session).fold(e => throw AssertionError(e), identity)
    try file.rows(0L).fold(e => throw AssertionError(e), identity)
    finally file.close()

  /** The bytes of each file under `root`, by its path. */
  def snapshot(root: Path): Map[Path, Array[Byte]] =
    Files.walk(root).iterator().asScala.filter(Files.isRegularFile(_)).map(p =>
      root.relativize(p) -> Files.readAllBytes(p)
    ).toMap

  /** The `seq` of each entry row of a page or a fragment, in their order. */
  def seqsOf(html: String): Vector[Long] = """data-seq="(\d+)"""".r.findAllMatchIn(html).map(_.group(1).toLong).toVector

  /** The status line and the rest of the reply to a request with the Host header `host`, on a socket. */
  def rawRequest(port: Int, method: String, host: String, path: String): String =
    val socket = Socket("127.0.0.1", port)
    try
      val out = PrintStream(socket.getOutputStream, true, UTF_8)
      out.print(s"$method $path HTTP/1.1\r\nHost: $host\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
      out.flush()
      val in = BufferedReader(InputStreamReader(socket.getInputStream, UTF_8))
      Iterator.continually(in.readLine()).takeWhile(_ != null).mkString("\n")
    finally socket.close()

  // ── Generators ──

  val text: Gen[String] = Gen.frequency(
    3 -> Gen.alphaNumStr.map(_.take(20)),
    1 -> Gen.const("line 1\nline 2 \"quoted\""),
    1 -> Gen.const("with \"\"\" three quotes\n"),
    1 -> Gen.const(Markup),
    2 -> Gen.asciiPrintableStr.map(_.take(30))
  )

  /** A text that holds `Markup`. */
  val marked: Gen[String] =
    for a <- Gen.alphaNumStr.map(_.take(8)); b <- Gen.alphaNumStr.map(_.take(8)) yield s"$a$Markup$b"

  def json(text: Gen[String]): Gen[Json] = text.map(t => Json.Object("k" -> Json.String(t)))

  /** An entry of each case of `Entry`, with the texts of `text`. */
  def entry(text: Gen[String]): Gen[Entry] =
    val id   = EffectId(1L, 0)
    val rule = GuardRule("exec", ArgMatch.AnyArgs)
    Gen.oneOf(
      Gen.const(Entry.Activated(Versions("3.10.0", "1"), Support.config(TurnKind.Chat, 3))),
      for t <- text; v <- json(text) yield Entry.Input(RequestId("m1"), t, Map("value" -> v), Source.User),
      Gen.const(Entry.TurnStarted),
      Gen.choose(1, 9).map(Entry.StepStarted(_)),
      for r <- text; t <- text; c <- Gen.option(text) yield Entry.Acted(r, t, c),
      for op <- text; a <- json(text) yield Entry.EffectStarted(id, op, a),
      Gen.oneOf(
        for j <- json(text); t <- text yield EffectResult.Value(j, t),
        text.map(EffectResult.Error(_)),
        Gen.const(EffectResult.NeedsApproval(rule)),
        Gen.const(EffectResult.Unknown)
      ).map(Entry.EffectDone(id, _)),
      for
        o       <- text
        outcome <- Gen.oneOf(
                     Gen.const(CellOutcome.Ok),
                     text.map(t => CellOutcome.CompileError(Vector(t))),
                     text.map(CellOutcome.Failed(_)),
                     Gen.const(CellOutcome.TimedOut(30_000L)),
                     json(text).map(CellOutcome.Submitted(_))
                   )
        w <- json(text)
      yield Entry.Observed(o, outcome, Map("w" -> w)),
      text.map(Entry.StopRequested(_)),
      for
        which <- Gen.oneOf(JobSelector.One(id), JobSelector.OfLastTurn, JobSelector.All)
        t     <- text
      yield Entry.JobsStopRequested(which, t),
      Gen.oneOf(GrantLifetime.values.toIndexedSeq).map(Entry.Granted(RequestId("g1"), rule, _)),
      for h <- text; c <- Gen.oneOf(true, false) yield Entry.ScopeRecorded(h, c),
      for m <- text; v <- json(text) yield Entry.ModelChanged(ModelChoice(m, Map("reasoning_effort" -> v))),
      Gen.oneOf(Gen.choose(0, 255).map(JobEnd.Exited(_)), Gen.const(JobEnd.Stopped)).map(Entry.JobEnded(id, _)),
      text.map(Entry.GoalChanged(_)),
      Gen.oneOf(StrategyName.values.toIndexedSeq).map(Entry.StrategyChanged(_)),
      Gen.choose(1, 500).map(Entry.GoalLoopStarted(_)),
      for r <- text; b <- text; m <- Gen.oneOf(true, false) yield Entry.GoalChecked(GoalCheck(m, r, b, same = !m)),
      Gen.oneOf(
        text.map(LoopEnd.Met(_)),
        text.map(LoopEnd.Blocked(_)),
        Gen.oneOf(LoopEnd.Limit, LoopEnd.Off, LoopEnd.Stopped, LoopEnd.Restarted)
      ).map(Entry.GoalLoopEnded(_)),
      Gen.choose(0L, 1_000_000L).map(Entry.DerivedRead(DerivationName.Memory, _)),
      text.map(t =>
        Entry.PromptRecorded(Vector(PromptField("task", t, Vector(PromptPart(0, t.length, Vector("all"))))))
      ),
      for
        m     <- text
        sign  <- Gen.oneOf(Gen.choose(1L, 9_999L).map(ReasoningSign.Tokens(_)), Gen.const(ReasoningSign.Text))
        f     <- text
        wrote <- Gen.oneOf(true, false)
      yield Entry.ReasoningProved(ReasoningProof("fake", m, sign, f, wrote)),
      for e <- text; s <- text yield Entry.Unparsed(e, s),
      for
        m       <- text
        counts  <- Gen.choose(1L, 1_000_000L).map(w => OverflowCounts(w, w + 1))
        learned <- Gen.oneOf(
                     Gen.const(OverflowLesson.ContextWindow(counts, counts.window)),
                     Gen.const(OverflowLesson.Part(0.5)),
                     Gen.choose(1L, 4_000_000L).map(chars =>
                       OverflowLesson.WindowAndRatio(
                         counts,
                         chars,
                         counts.window,
                         (chars.toDouble / counts.requested).max(1.0).min(4.0)
                       )
                     )
                   )
        result <- Gen.oneOf(OverflowResult.values.toSeq)
        error  <- text
      yield Entry.Overflowed(OverflowFacts(m, learned, result, error)),
      for
        m      <- text
        tokens <- Gen.choose(1L, 1_000_000L)
        known  <- Gen.choose(0L, tokens)
      yield Entry.Counted(CountFacts(m, tokens, tokens + known / 2, known)),
      text.map(t => Entry.Releasing(Vector(ReleaseItem.Keep(t, "fake")))),
      text.map(t => Entry.Released(ReleaseStep(ReleaseItem.Keep(t, "fake"), ReleaseResult.Failed(t)))),
      Gen.oneOf(
        text.map(TurnOutcome.Replied(_)),
        json(text).map(TurnOutcome.Submitted(_)),
        Gen.const(TurnOutcome.Exhausted),
        Gen.const(TurnOutcome.Aborted),
        Gen.const(TurnOutcome.Crashed),
        text.map(TurnOutcome.Failed(_))
      ).map(Entry.TurnEnded(_)),
      for
        o <- Gen.oneOf(
               Gen.const(SessionOutcome.Merged),
               Gen.const(SessionOutcome.Parked),
               text.map(SessionOutcome.Abandoned(_)),
               Gen.const(SessionOutcome.Replaced(SessionId("fake-session-2")))
             )
        r <- text
      yield Entry.Ended(o, r)
    )
