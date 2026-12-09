package dspy4s.harness.inspect

import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.harness.MemoryTree
import dspy4s.harness.host.HostSupport.withRoot
import dspy4s.harness.host.SessionFile
import dspy4s.harness.kernel.*
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAllNoShrink
import zio.blocks.schema.json.Json

import java.net.URI
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.{HttpClient, HttpRequest}

import InspectorLaws.*

/** The laws of the chat and the trajectory of a session (docs/code-harness/OBSERVABILITY.md, 5.7 and L23). */
class StoryLaws extends ScalaCheckSuite:

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  // ── Helpers ──

  /** The rows of `entries`, one second apart. An `Input` comes from the person, and each other entry from the harness.
    */
  private def rowsOf(entries: Vector[Entry]): Vector[SessionFile.Row] =
    entries.zipWithIndex.map { (entry, i) =>
      val source = entry match
        case Entry.Input(_, _, _, _) => Source.User
        case _                       => Source.Harness
      val logged = Logged(i.toLong, Meta(Start + i * 1000L, source, Taint.Trusted, required = true), entry)
      SessionFile.Row(i.toLong, true, "", Right(logged))
    }

  private def n(x: Long): Json = Json.Number(BigDecimal(x))

  /** An exchange with a plain reply. `usage` is the prompt tokens, the completion tokens and the cached tokens. With
    * `withCached = false`, the usage has no cached tokens. `link` is the key and the name of the link of a probe or of
    * a child (docs/code-harness/OBSERVABILITY.md, 4.2).
    */
  private def exchange(
      id         : String,
      after      : Long,
      predictor  : String,
      at         : Long                       = Start,
      ended      : Long                       = Start + 700L,
      first      : Option[Long]               = None,
      status     : Long                       = 200L,
      usage      : Option[(Long, Long, Long)] = None,
      error      : Option[String]             = None,
      index      : Int                        = 0,
      stream     : Boolean                    = false,
      open       : Boolean                    = false,
      withCached : Boolean                    = true,
      requestBody: String                     = "{}",
      link       : Option[(String, String)]   = None
  ): Exchange =
    val labels = Vector(
      "kind"      -> Json.String("request"),
      "id"        -> Json.String(id),
      "after"     -> n(after),
      "predictor" -> Json.String(predictor),
      "at"        -> n(at),
      "stream"    -> Json.Boolean(stream),
      "body"      -> Json.String(requestBody),
      "url"       -> Json.String("http://test.invalid/v1/chat/completions")
    )
    val request = Json.Object((labels ++ link.map((key, name) => key -> Json.String(name)))*)
    val body    = usage.fold("{}") { (p, c, cached) =>
      val details = if withCached then s""","prompt_tokens_details":{"cached_tokens":$cached}""" else ""
      s"""{"usage":{"prompt_tokens":$p,"completion_tokens":$c$details}}"""
    }
    val fields = Vector(
      "kind"   -> Json.String("reply"),
      "id"     -> Json.String(id),
      "at"     -> n(ended),
      "status" -> n(status),
      "body"   -> Json.String(body)
    ) ++ first.map("first" -> n(_)) ++ error.map("error" -> Json.String(_))
    Exchange(index, request, Option.when(!open)(Json.Object(fields*)))

  /** The turn of the fixture, with a policy call in each step and a summary call after the output of the cell. */
  private val calls = Vector(
    exchange("x1", 3L, "policy", Start + 3000L, Start + 4200L, Some(Start + 3200L), usage = Some((1000L, 100L, 920L))),
    exchange("x2", 7L, "compress", Start + 7000L, Start + 7500L, usage = Some((300L, 50L, 0L)), index = 1),
    exchange("x3", 8L, "policy", Start + 8000L, Start + 8600L, usage = Some((1200L, 30L, 1100L)), index = 2)
  )

  private def turnOf(items: Vector[Item]): Turn =
    items.collectFirst { case Item.OfTurn(turn) => turn }.getOrElse(fail(s"no turn in $items"))

  private def seqs(rows: Vector[SessionFile.Row]): Vector[Long] = rows.map(_.seq)

  /** A link of a row to the page of an exchange: the id, the number in the title, and the number in the label. */
  private val Xref =
    ("""<a class="xref" href="/s/fake-session-1/x/([^"]+)" title="Exchange (\d+): the HTTP request and its reply"""" +
      """(?: rel="noopener noreferrer" target="_blank")?>#(\d+)</a>""").r

  // The helpers of L37: generators of totals and of requests, the totals of the items, and the numbers of a row.

  private val someTotals: Gen[Totals] =
    for
      requests <- Gen.choose(0, 50)
      usages   <- Gen.choose(0, 50)
      longs    <- Gen.listOfN(7, Gen.choose(0L, 1_000_000L))
    yield Totals(requests, usages, longs(0), longs(1), longs(2), longs(3), longs(4), longs(5), longs(6))

  /** The facts of a request of a generator: its start and its time from `Start`, the time to its first line, its prompt
    * and completion tokens, its cached tokens, and whether it has a reply.
    */
  private final case class Plan(
      at    : Long,
      took  : Long,
      first : Option[Long],
      usage : Option[(Long, Long)],
      cached: Option[Long],
      open  : Boolean
  ):
    def exchange(id: String, after: Long, predictor: String, index: Int): Exchange =
      StoryLaws.this.exchange(
        id,
        after,
        predictor,
        Start + at,
        Start + at + took,
        first.map(f => Start + at + f),
        usage = usage.map((p, c) => (p, c, cached.getOrElse(0L))),
        index = index,
        open = open,
        withCached = cached.isDefined
      )

  private val plans: Gen[Plan] =
    for
      at     <- Gen.choose(0L, 40_000L)
      took   <- Gen.choose(0L, 3000L)
      first  <- Gen.option(Gen.choose(0L, took))
      usage  <- Gen.option(Gen.zip(Gen.choose(0L, 5000L), Gen.frequency(1 -> Gen.const(0L), 4 -> Gen.choose(1L, 500L))))
      cached <- Gen.option(Gen.choose(0L, 5000L))
      open   <- Gen.prob(0.2)
    yield Plan(at, took, first, usage, cached, open)

  private val DataT = """data-t="([0-9 ]+)"""".r

  private def cells(time: String, io: String, cached: String, speed: String): String =
    Vector(time, io, cached, speed).map(c => s"""<span class="n">$c</span>""").mkString

  // ── L23 ──

  property("Story L23: each entry and each exchange is in exactly one item, and the items keep the order") {
    val journal   = Gen.frequency(3 -> Gen.listOf(entry(text)).map(_.toVector), 1 -> Gen.const(turn))
    val predictor = Gen.oneOf("policy", "compress", "merge", "shorten", "subQuery", "none")
    forAllNoShrink(journal, Gen.listOf(Gen.zip(Gen.choose(-1L, 40L), predictor))) { (entries, raw) =>
      val rows      = rowsOf(entries)
      val exchanges = raw.toVector.zipWithIndex.map { case ((after, p), i) => exchange(s"x$i", after, p) }
      val items     = Story.of(rows, exchanges)
      assertEquals(items.flatMap(_.seqs), seqs(rows))
      assertEquals(items.flatMap(_.exchangeIds).sorted, exchanges.map(_.id).sorted)
      // The key of each item is its place in the journal, so the follow can replace the items from a `seq`.
      assertEquals(items.map(_.key), items.map(_.key).sorted)
    }
  }

  property("Story L24: a new prompt comes right before the item that holds its call, with the key of that item") {
    val journal   = Gen.frequency(3 -> Gen.listOf(entry(text)).map(_.toVector), 1 -> Gen.const(turn))
    val predictor = Gen.oneOf("policy", "compress", "subQuery", "none")
    val call      = Gen.zip(Gen.choose(-1L, 40L), predictor, Gen.prob(0.5))
    val prompt    = Prompt("FAKE-INSTRUCTIONS", Vector.empty, Vector.empty, "", inSystem = true)
    forAllNoShrink(journal, Gen.listOf(call)) { (entries, raw) =>
      val rows      = rowsOf(entries)
      val exchanges = raw.toVector.zipWithIndex.map { case ((after, p, _), i) => exchange(s"x$i", after, p) }
      val marked    = raw.toVector.zip(exchanges).collect { case ((_, _, true), x) => x }
      val items     = Story.of(rows, exchanges, marked.map(x => x.id -> PromptMark(x, prompt, None, None)).toMap)
      // The new prompts hold no entry and no exchange, and the keys still go up.
      assertEquals(items.flatMap(_.seqs), seqs(rows))
      assertEquals(items.flatMap(_.exchangeIds).sorted, exchanges.map(_.id).sorted)
      assertEquals(items.map(_.key), items.map(_.key).sorted)
      val news = items.zipWithIndex.collect { case (Item.NewPrompt(mark, at), i) => (i, mark, at) }
      assertEquals(news.map(_._2.call.id).sorted, marked.map(_.id).sorted)
      news.foreach { (i, mark, at) =>
        val holder = items.drop(i + 1).find { case Item.NewPrompt(_, _) => false; case _ => true }
        assert(holder.exists(h => h.key == at && h.exchangeIds.contains(mark.call.id)), items.toString)
      }
    }
  }

  test("Story L23: a turn holds its message, and a step its policy calls, its Acted, its calls, its output") {
    val items = Story.of(rowsOf(turn), calls)
    assertEquals(items.size, 2, items.toString)
    assert(
      items.head match
        case Item.Note(row) => row.seq == 0L;
        case _              => false
      ,
      items.head.toString
    )
    val t = turnOf(items)
    assertEquals(t.message.map(_.seq), Some(1L))
    assertEquals(t.start.seq, 2L)
    assertEquals(t.end.map(_.seq), Some(10L))
    assertEquals(t.steps.map(_.start.seq), Vector(3L, 8L))
    t.steps.head.parts match
      case Vector(
            Part.Model(Vector(x1), Some(acted)),
            Part.Cell(code),
            Part.Call(started, Some(done)),
            Part.Output(output),
            Part.Memory(Vector(x2))
          ) => assertEquals(
          (x1.id, acted.seq, code.seq, started.seq, done.seq, output.seq, x2.id),
          ("x1", 4L, 4L, 5L, 6L, 7L, "x2")
        )
      case other => fail(s"the parts of step 1: $other")
    t.steps(1).parts match
      case Vector(Part.Model(Vector(x3), Some(acted))) => assertEquals((x3.id, acted.seq), ("x3", 9L))
      case other                                       => fail(s"the parts of step 2: $other")
  }

  test("Story L23: a policy call of a probe or of a child is a model call of the step, not a policy call of the step") {
    val linked = Vector(
      exchange("x8", 5L, "policy", Start + 5100L, Start + 5400L, index = 3, link = Some("child" -> "fake-1.fake-2")),
      exchange("x9", 5L, "policy", Start + 5500L, Start + 5800L, index = 4, link = Some("probe" -> "fake-1.5.0"))
    )
    val parts = turnOf(Story.of(rowsOf(turn), calls ++ linked)).steps.flatMap(_.parts)
    val llm   = parts.collect { case Part.Llm(x) => x.id }
    val model = parts.collect { case Part.Model(xs, _) => xs.map(_.id) }.flatten
    assertEquals(llm.filter(Set("x8", "x9")).sorted, Vector("x8", "x9"), parts.toString)
    assertEquals(model, Vector("x1", "x3"), parts.toString)
  }

  test("Story L23: the numbers of a turn are the counts and the sums of its parts") {
    val plain = Story.summary(turnOf(Story.of(rowsOf(turn), calls)))
    // The totals are of each request of the turn: the two policy calls and the summary call (L37).
    val requests = Totals(3, 3, 2300L, 2500L, 180L, 2020L, 2500L, 180L, 2100L)
    assertEquals(plain, Summary(Some(8000L), steps = 2, cells = 1, calls = 1, totals = requests, errors = 0))
    // A cell that fails, a call that gives an error, and an exchange with the status 500 are three errors.
    val bad = turn.map {
      case Entry.Observed(o, _, w) => Entry.Observed(o, CellOutcome.Failed("FAKE-BOOM"), w)
      case Entry.EffectDone(id, _) => Entry.EffectDone(id, EffectResult.Error("FAKE-NO-FILE"))
      case other                   => other
    }
    val failing = calls.updated(2, exchange("x3", 8L, "policy", status = 500L))
    assertEquals(Story.summary(turnOf(Story.of(rowsOf(bad), failing))).errors, 3)
  }

  test("Story L23: the row of a model call gives its time, its tokens, its cached part and its speed") {
    val html = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(turn), calls), Start)
    assert(html.contains("1.2 s"), html)
    assert(html.contains("1,000 → 100"), html)
    assert(html.contains("92%"), html)
    assert(html.contains("100 tok/s"), html)
    assert(html.contains("""href="/s/fake-session-1/x/x1""""), html)
  }

  test("Story L23: an end that is not a reply has its words, and a turn that runs shows Working") {
    def endOf(outcome: Option[TurnOutcome]): String =
      val entries = turn.dropRight(1) ++ outcome.map(Entry.TurnEnded(_)).toVector
      Story.endText(turnOf(Story.of(rowsOf(entries), Vector.empty)))
    assertEquals(endOf(Some(TurnOutcome.Replied("FAKE-REPLY"))), "FAKE-REPLY")
    assert(endOf(Some(TurnOutcome.Aborted)).contains("stopped"))
    assert(endOf(Some(TurnOutcome.Crashed)).contains("crashed"))
    assert(endOf(Some(TurnOutcome.Exhausted)).contains("steps"))
    assert(endOf(Some(TurnOutcome.Failed("FAKE-WHY"))).contains("FAKE-WHY"))
    assert(endOf(Some(TurnOutcome.Submitted(Json.String("FAKE-VALUE")))).contains("FAKE-VALUE"))
    assert(endOf(None).contains("Working"))
  }

  test("Story L23: the views escape each text of the journal") {
    val entries = Vector(
      Entry.Input(RequestId("m1"), Markup, Map.empty, Source.User),
      Entry.TurnStarted,
      Entry.StepStarted(1),
      Entry.Acted(Markup, Markup, Some(Markup)),
      Entry.EffectStarted(EffectId(1L, 0), "read", Json.Object("path" -> Json.String(Markup))),
      Entry.EffectDone(EffectId(1L, 0), EffectResult.Error(Markup)),
      Entry.Observed(Markup, CellOutcome.Failed(Markup), Map.empty),
      Entry.StepStarted(2),
      Entry.Unparsed(Markup, Markup),
      Entry.TurnEnded(TurnOutcome.Failed(Markup)),
      Entry.StopRequested(Markup)
    )
    val html = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(entries), Vector.empty), Start)
    assert(!html.contains(Markup), html)
    assert(html.contains(Html.escape(Markup)), html)
  }

  // ── The chat view of design A ──

  private def sectionOf(html: String, key: Long): String =
    val start = html.indexOf(s"""data-key="$key"""")
    if start < 0 then fail(s"no item $key in $html")
    else html.substring(html.lastIndexOf("<section", start), html.indexOf("</section>", start))

  test(
    "Story L23: the chat gives an entry outside a turn in words, and only the trajectory has a record of the harness"
  ) {
    val effort  = Map("reasoning_effort" -> Json.String("high"))
    val entries = turn ++
      Vector(
        Entry.ScopeRecorded("FAKE-HEAD", clean = true),
        Entry.ModelChanged(ModelChoice("FAKE-MODEL", effort)),
        Entry.StrategyChanged(dspy4s.harness.guest.StrategyName.PrefixSummary)
      )
    val html    = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(entries), calls), Start)
    val started = sectionOf(html, 0L)
    assert(started.contains("""<div class="ev c-only"><span><b>Session started</b> """), started)
    assert(started.contains(" · fake-model · work mode with children · 3 steps a turn"), started)
    assert(started.contains("""<div class="t-only">"""), started)
    // ScopeRecorded has no words, so only the trajectory shows it.
    val scope = sectionOf(html, 11L)
    assert(scope.startsWith("""<section class="item other quiet""""), scope)
    assert(!scope.contains("c-only"), scope)
    assert(sectionOf(html, 12L).contains("<b>Model</b> ") && html.contains(" · FAKE-MODEL · effort high</span>"), html)
    val strategy = sectionOf(html, 13L)
    assert(
      strategy.contains("<b>Context strategy</b> ") && strategy.contains(" · Recent turns and one summary"),
      strategy
    )
  }

  test("Story L26: the code of a cell in the trajectory has the colors of Scala") {
    val html = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(turn), calls), Start)
    val code = Highlight.sourceHtml("""val n = api.read("notes.txt").linesIterator.size""")
    assert(code.startsWith("""<span class="t-keyword">val</span> <span class="t-def">n</span> = """), code)
    assert(html.contains(s"<details><summary>code</summary><pre>$code</pre>"), html)
  }

  // ── L29: the requests in the trajectory ──

  property("Story L29: the rows link each exchange once, by its number, and the row of a prompt links none") {
    val journal   = Gen.frequency(3 -> Gen.listOf(entry(text)).map(_.toVector), 1 -> Gen.const(turn))
    val predictor = Gen.oneOf("policy", "compress", "merge", "shorten", "subQuery", "none")
    val call      = Gen.zip(Gen.choose(-1L, 40L), predictor, Gen.prob(0.3))
    val prompt    = Prompt("FAKE-INSTRUCTIONS", Vector.empty, Vector.empty, "", inSystem = true)
    forAllNoShrink(journal, Gen.listOf(call)) { (entries, raw) =>
      val exchanges = raw.toVector.zipWithIndex.map { case ((after, p, _), i) => exchange(s"x$i", after, p, index = i) }
      val marks     = raw.toVector.zip(exchanges).collect { case ((_, _, true), x) =>
        x.id -> PromptMark(x, prompt, None, None)
      }.toMap
      val html       = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(entries), exchanges, marks), Start)
      val trajectory = """(?s)<div class="brief c-only">.*?(?=<div class="traj t-only">)""".r.replaceAllIn(html, "")
      val links      = Xref.findAllMatchIn(trajectory).map(m => (m.group(1), m.group(2), m.group(3))).toVector
      assertEquals(links.map(_._1).sorted, exchanges.map(_.id).sorted)
      val numbers = exchanges.map(x => x.id -> (x.index + 1).toString).toMap
      links.foreach((id, title, label) => assertEquals((title, label), (numbers(id), numbers(id))))
      """(?s)<summary class="r k-system">.*?</summary>""".r.findAllIn(html).foreach(head =>
        assert(!head.contains("href="), head)
      )
    }
  }

  test("Story L29: an HTTP row gives the number, the path, the status and the numbers of a request, before its reply") {
    val failed                   = exchange("x4", 5L, "subQuery", status = 500L, error = Some("FAKE-BOOM"), index = 3, stream = true)
    val open                     = exchange("x5", 6L, "subQuery", index = 4, open = true)
    val html                     = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(turn), calls ++ Vector(failed, open)), Start)
    def link(id: String, k: Int) =
      s"""<a class="xref" href="/s/fake-session-1/x/$id" title="Exchange $k: the HTTP request and its reply">#$k</a>"""
    val first = """<div class="r k-http"><span class="kind">HTTP</span><div class="sum">""" +
      s"""${link("x1", 1)} <span class="note">POST /v1/chat/completions · 200</span></div>""" +
      """<span class="n">1.2 s</span><span class="n">1,000 → 100</span><span class="n">92%</span>""" +
      """<span class="n">100 tok/s</span></div>"""
    // The MODEL row has the text of the Acted, with no link and no numbers.
    val model = """<div class="r k-model"><span class="kind">MODEL</span><div class="sum">Reading notes.txt.""" +
      """<details class="reasoning"><summary>Reasoning</summary><pre>I read the file.</pre></details></div>""" +
      """<span class="n"></span>""" * 4 + "</div>"
    assert(html.contains(first) && html.contains(model), html)
    assert(html.indexOf(first) < html.indexOf(model), html)
    // A request of another predictor names it, a stream says so, and a failed request is a bad row with its error.
    assert(
      html.contains(
        """<div class="r k-http bad"><span class="kind">HTTP</span><div class="sum">""" +
          s"""${link("x4", 4)} <span class="note">subQuery · POST /v1/chat/completions · 500 · stream · """ +
          "error: FAKE-BOOM</span></div>"
      ),
      html
    )
    assert(
      html.contains(s"""${link(
          "x5",
          5
        )} <span class="note">subQuery · POST /v1/chat/completions · no reply yet</span>"""),
      html
    )
    // The memory row links its call by its number.
    assert(
      html.contains(s"""<div class="r k-memory"><span class="kind">MEMORY</span><div class="sum">1 compress """ +
        s"""<span class="link">${link("x2", 2)}</span></div>"""),
      html
    )
  }

  test("Story: the memory in a turn links the exact nodes from the policy request") {
    val body = Json.Object("messages" -> Json.Array(
      Json.Object(
        "role"    -> Json.String("system"),
        "content" -> Json.String(
          s"[[ ## completed ## ]]\n[[ ## apiReference ## ]]\napi\n[[ ## memory ## ]]\n${MemoryTree.Header}\n" +
            "[1.0] <summary> & content [7.7]\n[0.2] Later message"
        )
      ),
      Json.Object(
        "role"    -> Json.String("user"),
        "content" -> Json.String(
          "[[ ## observation ## ]]\n[0.9] This line is not in memory"
        )
      )
    )).print
    val exchanges = Vector(
      exchange("builder", 3L, "compress", requestBody = body.replace("[1.0]", "[0.6]")),
      exchange("policy", 3L, "policy", requestBody = body)
    )
    val session = SessionId("fake-session-1")
    val rows    = rowsOf(turn.patch(4, Vector(Entry.DerivedRead(DerivationName.Memory, 4L, Some(Vector("0.0")))), 0))
    val html    = Story.html(session, Story.of(rows, exchanges), Start)
    assert(html.contains("Memory in context · 2 nodes"), html)
    assert(html.contains("Policy request") && html.contains("/s/fake-session-1/x/policy"), html)
    assert(html.contains(s"""href="/s/fake-session-1/memory/1.0"""") && html.contains("Messages 1–2"), html)
    assert(html.contains(s"""href="/s/fake-session-1/memory/0.2""""), html)
    assert(html.contains("&lt;summary&gt; &amp; content [7.7]"), html)
    Vector("0.0", "0.6", "0.9", "7.7").foreach(ref => assert(!html.contains(s"/memory/$ref"), html))
  }

  test("Story: the memory in a turn reads a policy request with the header from before the tail") {
    // A session from before the tail of the memory tree (CODE_HARNESS_DESIGN.md, 7.3) has the old header in its
    // recorded requests, and its journal has no nodes in `DerivedRead`.
    val old = "The memory of this session before this turn, oldest first. Each line is [ref] summary. " +
      "Read a part with zoom(ref)."
    val body = Json.Object("messages" -> Json.Array(
      Json.Object(
        "role"    -> Json.String("system"),
        "content" -> Json.String(
          s"[[ ## completed ## ]]\n[[ ## apiReference ## ]]\napi\n[[ ## memory ## ]]\n$old\n" +
            "[1.0] The first two messages\n[0.2] Later message"
        )
      )
    )).print
    val session = SessionId("fake-session-1")
    val rows    = rowsOf(turn.patch(4, Vector(Entry.DerivedRead(DerivationName.Memory, 4L, None)), 0))
    val html    = Story.html(session, Story.of(rows, Vector(exchange("policy", 3L, "policy", requestBody = body))), Start)
    assert(html.contains("Memory in context · 2 nodes"), html)
    assert(html.contains(s"""href="/s/fake-session-1/memory/1.0""""), html)
  }

  test("Story: a turn distinguishes a saved empty memory view, journal nodes and a missing record") {
    val session                                     = SessionId("fake-session-1")
    def shown(refs: Option[Vector[String]]): String =
      val rows = rowsOf(turn.patch(4, Vector(Entry.DerivedRead(DerivationName.Memory, 4L, refs)), 0))
      Story.html(session, Story.of(rows, Vector.empty), Start)
    val recorded = shown(Some(Vector("0.0", "0.1")))
    assert(recorded.contains("Memory in context · 2 nodes") && recorded.contains("Journal entry #4"), recorded)
    assert(recorded.contains(s"""href="/s/fake-session-1/memory/0.1""""), recorded)
    assert(shown(Some(Vector.empty)).contains("The policy context has no memory nodes."))
    assert(shown(None).contains("Memory in context · No record available"))
  }

  test("Story L29: the steps have their numbers from 1, as the status of the prompt") {
    val html = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(turn), calls), Start)
    // The fixture has StepStarted(1) and StepStarted(2), so the steps are 2 and 3.
    val head = """<div class="r step-head"><span class="kind"></span><div class="sum">"""
    assert(html.contains(s"${head}Step 2 · ") && html.contains(s"${head}Step 3 · "), html)
    assert(!html.contains(s"${head}Step 1 · "), html)
    assert(html.contains("""<div class="bstep"><span class="i">2</span>"""), html)
    assert(html.contains("""<div class="bstep"><span class="i">3</span>"""), html)
  }

  // ── L30: the notes of the trajectory ──

  property("Story L30: a NOTE row gives its entry in words, with the card of the entry behind a click") {
    forAllNoShrink(entry(text)) { e =>
      val rows = rowsOf(Vector(e))
      val html = Story.html(SessionId("fake-session-1"), Story.of(rows, Vector.empty), Start)
      e match
        // An Input alone is a message, and a TurnStarted alone is a turn, so they have no NOTE row.
        case Entry.Input(_, _, _, _) | Entry.TurnStarted    => ()
        case _: Entry.DerivedRead | Entry.PromptRecorded(_) => assert(!html.contains("k-note"), html)
        case _                                              =>
          val (title, facts) = Story.words(rows.head).getOrElse(fail(s"no words for $e"))
          val card           = rows.head.logged.fold(error => fail(error), EntryViews.card)
          assert(
            html.contains(
              s"""<div class="r k-note"><span class="kind">NOTE</span><div class="sum"><b>${Html.escape(title)}""" +
                s"""</b> <span class="note">${Html.escape(facts)}</span><details><summary>entry</summary>""" +
                s"""<div class="v-card">$card</div></details></div>"""
            ),
            html
          )
          // The row has no Scala text of the entry.
          assert(!html.contains(Html.escape(ScalaText.of(e))), html)
    }
  }

  test("Story L30: the records of the harness and the entries of a turn out of their place have their words") {
    val entries = Vector(
      Entry.StepStarted(1),
      Entry.Acted("FAKE-REASONING", "FAKE-TEXT\nFAKE-LINE-2", None),
      Entry.EffectStarted(EffectId(1L, 0), "read", Json.Null),
      Entry.EffectDone(EffectId(1L, 0), EffectResult.Error("FAKE-NO-FILE")),
      Entry.Observed("", CellOutcome.Ok, Map.empty),
      Entry.TurnEnded(TurnOutcome.Replied("FAKE-REPLY")),
      Entry.ScopeRecorded("0123456789abcdef", clean = false)
    )
    val html                                       = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(entries), Vector.empty), Start)
    def line(i: Int, title: String, facts: String) =
      val tail = if facts.isEmpty then "" else s" · $facts"
      s"""<b>$title</b> <span class="note">${Html.minute(Start + i * 1000L)}$tail</span>"""
    Vector(
      line(0, "Step 2", ""),
      line(1, "Model text", "FAKE-TEXT"),
      line(2, "API call", "read"),
      line(3, "API result", "error: FAKE-NO-FILE"),
      line(4, "Cell output", "ok"),
      line(5, "Turn ended", "The turn ended with a reply: FAKE-REPLY"),
      line(6, "Scope", "git head 0123456789ab · with changes")
    ).foreach(expected => assert(html.contains(expected), s"$expected in $html"))
    // A row that does not decode is a bad NOTE row, with no card.
    val bad    = Vector(SessionFile.Row(0L, required = true, "{", Left("FAKE-ERROR")))
    val broken = Story.html(SessionId("fake-session-1"), Story.of(bad, Vector.empty), Start)
    assert(
      broken.contains(
        """<div class="r k-note bad"><span class="kind">NOTE</span><div class="sum"><b>A row that does not """ +
          """decode</b> <span class="note">#0</span></div>"""
      ),
      broken
    )
    // The first entry of the fixture is the start of the session, in the words of the chat.
    val start = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(turn), calls), Start)
    assert(
      start.contains(
        s"""<b>Session started</b> <span class="note">${Html.minute(
            Start
          )} · fake-model · work mode with children · """ +
          "3 steps a turn</span>"
      ),
      start
    )
  }

  // ── L31: the text of the model ──

  test("Story L31: the MODEL row and the list of the steps show the Markdown of the text of the model") {
    val text    = "I **read** the `file`.\nFAKE-LINE-2 with *em*"
    val entries = turn.map {
      case Entry.Acted(r, "Reading notes.txt.", c) => Entry.Acted(r, text, c)
      case other                                   => other
    }
    val html  = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(entries), calls), Start)
    val first = "I <strong>read</strong> the <code>file</code>."
    assert(
      html.contains(
        s"""<div class="r k-model"><span class="kind">MODEL</span><div class="sum">$first<details><summary>all""" +
          s"""</summary><div class="md">${Markdown.html(text)}</div></details><details class="reasoning">"""
      ),
      html
    )
    assert(html.contains(s"""<span class="t">$first</span>"""), html)
    // A short text has no click.
    assert(html.contains("""<div class="sum">notes.txt has 42 lines.<details class="reasoning">"""), html)
  }

  test("Story L23: the work line of a turn opens a short list of its steps, and the turn holds its numbers") {
    val html = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(turn), calls), Start)
    assert(
      html.contains(
        """<section class="item turn" data-key="1" data-ms="8000" data-steps="2" """ +
          """data-t="3 3 2300 2500 180 2020 2500 180 2100">"""
      ),
      html
    )
    assert(html.contains("""<summary><span class="mk ok">✓</span>Worked 8.0 s · 2 steps · 1 cell · 1 call"""), html)
    assert(html.contains("""<div class="brief c-only">"""), html)
    assert(
      html.contains(
        """<span class="t">Reading notes.txt.</span><details data-code="4"><summary class="c">Code <code>val n = """ +
          """api.read(&quot;notes.txt&quot;).linesIterator.size</code></summary>"""
      ),
      html
    )
    assert(
      html.contains("""<details data-output="7"><summary class="c">Output <span class="ok">✓</span> """ +
        """<code>val n: Int = 42</code></summary>"""),
      html
    )
    assert(html.contains("""<span class="t">The reply</span>"""), html)
    val httpRows  = """<span class="bexchanges">(.*?)</span>""".r
    val stepLinks = """(?s)<div class="bstep"><span class="i">(\d+)</span>(.*?)<span class="n">""".r
      .findAllMatchIn(html).map { step =>
        val exchanges =
          httpRows.findAllMatchIn(step.group(2)).flatMap(r => Xref.findAllMatchIn(r.group(1))).map { link =>
            assert(link.matched.contains("""target="_blank""""), link.matched)
            link.group(1) -> link.group(3)
          }.toVector
        step.group(1) -> exchanges
      }.toVector
    assertEquals(stepLinks, Vector("2" -> Vector("x1" -> "1", "x2" -> "2"), "3" -> Vector("x3" -> "3")))
    assert(html.contains("""<div class="bfoot">1 memory summary · 500 ms · <button data-goto>"""), html)
    assert(html.contains("""<div class="traj t-only">"""), html)
    // A cell that failed has a ✗.
    val failed = turn.map {
      case Entry.Observed(o, _, w) => Entry.Observed(o, CellOutcome.Failed("FAKE-BOOM"), w)
      case other                   => other
    }
    val bad = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(failed), calls), Start)
    assert(bad.contains("""<summary class="c">Output <span class="bad">✗</span> <code>val n: Int = 42</code>"""), bad)
  }

  test("Story L23: Chat shows exchanges at their place before the reply, during the cell, or after its output") {
    val session = SessionId("fake-session-1")
    val nested  = exchange("during-cell", 5L, "subQuery", index = 3)
    val html    = Story.html(session, Story.of(rowsOf(turn), calls :+ nested), Start)
    val brief   =
      html.slice(html.indexOf("""<div class="brief c-only">"""), html.indexOf("""<div class="traj t-only">"""))
    val events = Vector(
      Story.xref(session, calls(0), newTab = true),
      "Reading notes.txt.",
      "Code <code>val n =",
      "HTTP · subQuery " + Story.xref(session, nested, newTab = true),
      "Output " + """<span class="ok">✓</span> <code>val n: Int = 42</code>""",
      "HTTP · memory summary " + Story.xref(session, calls(1), newTab = true),
      "HTTP " + Story.xref(session, calls(2), newTab = true),
      """<span class="t">The reply</span>"""
    )
    val positions = events.map(brief.indexOf(_))
    assert(positions.forall(_ >= 0), brief)
    assertEquals(positions, positions.sorted)
  }

  private def outputPanel(entries: Vector[Entry], exchanges: Vector[Exchange]): String =
    val html = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(entries), exchanges), Start)
    """(?s)<details data-output="7">(.*?)</details>""".r.findFirstMatchIn(html)
      .map(_.group(1)).getOrElse(fail("Missing output disclosure for entry #7"))

  test("Story L23: Chat folds the full recorded cell code under its first line, including while the cell runs") {
    val first   = "val message = \"" + "x" * 140 + "\""
    val source  = s"\r\n  $first\r\n\n  println(message + \" <tag> & end\")\n"
    val entries = turn.updated(4, Entry.Acted("", "Read the file.", Some(source)))
    val panel   =
      """(?s)<details data-code="4"><summary class="c">Code(.*?) <code>(.*?)</code></summary><pre><code>(.*?)</code></pre></details>""".r
    for (journal, pending) <- Vector(entries -> "", entries.take(5) -> """ <span class="run">…</span>""") do
      val html = Story.html(SessionId("fake-session-1"), Story.of(rowsOf(journal), calls.take(1)), Start)
      val code = panel.findFirstMatchIn(html).getOrElse(fail("Missing Code row for entry #4"))
      assertEquals(code.group(1), pending)
      assertEquals(code.group(2), Html.escape(first.take(120)) + "…")
      assertEquals(code.group(3).replaceAll("</?span[^>]*>", ""), Html.escape(source).replace("\r", "&#13;"))
      assertEquals("data-code=".r.findAllIn(html).size, 1)
  }

  test("Story L23: expanded output shows the exact next policy observation and marks the recorded cut") {
    val start   = "\n  <tag> & text\r\n[[ ## completed ## ]]\n\n[[ ## observation ## ]]\n"
    val kept    = start + "a" * (4000 - start.length)
    val tail    = "unsent tail"
    val note    = s"[${tail.length} more characters were cut. Print a smaller part of the value to see them.]"
    val rest    = "\nThe cell took 0.1 s.\nThe person wrote: keep going.\n  \n"
    val entries = turn.map {
      case Entry.Observed(_, outcome, writes) => Entry.Observed(kept + tail, outcome, writes)
      case e                                  => e
    }
    val current               = s"[[ ## status ## ]]\nStep 3\n\n[[ ## observation ## ]]\n$kept\n$note$rest"
    val reminder              = "Respond with the corresponding output fields, starting with the field `[[ ## text ## ]]`."
    def user(s: String): Json = Json.Object("role" -> Json.String("user"), "content" -> Json.String(s))
    val body                  = Json.Object("messages" ->
      Json.Array(user("[[ ## observation ## ]]\nold history"), user(current + "\n\n" + reminder)))
    val memory = exchange("memory-first", 8L, "compress", index = 2)
    val policy = exchange("next-policy", 8L, "policy", index = 3, open = true, requestBody = body.print)
    val panel  = outputPanel(entries, calls.take(2) ++ Vector(memory, policy))
    val link   = Story.xref(SessionId("fake-session-1"), policy, newTab = true)
    assert(panel.contains(s"Observation sent in exchange $link · Cut after 4,000 characters"))
    val expected = Html.escape(kept).replace("\r", "&#13;") + s"\n<mark>$note</mark>" + rest
    assert(panel.contains(s"""<pre tabindex="0"><code>$expected</code></pre>"""))
    Seq(tail, memory.id, "old history", reminder).foreach(s => assert(!panel.contains(s), s))
  }

  test("Story L23: an observation keeps its whitespace and marker lines in a policy request with the task in user") {
    val task   = "[[ ## task ## ]]\nExample:\n\n[[ ## observation ## ]]\nexample output"
    val value  = "  first line\n\n[[ ## status ## ]]\nprinted status\n\n[[ ## observation ## ]]\nlast line\n\n"
    val fields = s"$task\n\n[[ ## status ## ]]\nStep 3.\n\n[[ ## observation ## ]]\n$value"
    val part   = Json.Object("type" -> Json.String("input_text"), "text" -> Json.String(fields))
    val user   = Json.Object("role" -> Json.String("user"), "content" -> Json.Array(part))
    val body   = Json.Object("input" -> Json.Array(user)).print
    assertEquals(Chat.policyObservation(exchange("next", 8L, "policy", requestBody = body)), Some(value))
  }

  test("Story L23: expanded output marks the middle cut and keeps the tail") {
    val note    = "[90 characters were cut from the middle. Read saved command output with println(execOutput(4, 2, 20)).]"
    val entries = turn.map {
      case Entry.Observed(_, outcome, writes) => Entry.Observed(s"first\n$note\nlast", outcome, writes)
      case e                                  => e
    }
    val panel = outputPanel(entries, calls.take(2))
    assert(panel.contains(s"first\n<mark>$note</mark>\nlast"), panel)
  }

  test("Story L23: expanded output identifies the journal when the next step has no recorded observation") {
    val current =
      """{"messages":[{"role":"user","content":"[[ ## observation ## ]]\nold history"},{"role":"user","content":"current input"}]}"""
    val request = exchange("no-observation", 8L, "policy", requestBody = current)
    val missing = outputPanel(turn, calls.take(2) :+ request)
    assert(missing.contains("Recorded cell output · Observation unavailable in exchange"))
    assert(!missing.contains("old history"))
    val nextTurn = (turn.take(8) :+ Entry.TurnEnded(TurnOutcome.Replied("done"))) ++ turn.drop(1)
    val last     = outputPanel(nextTurn, Vector(exchange("other-turn", 11L, "policy")))
    assert(last.contains("Recorded cell output · No next step request recorded"))
    assert(!last.contains("other-turn"))
    Seq(missing, last).foreach(panel =>
      assert(panel.contains("""<pre tabindex="0"><code>val n: Int = 42</code></pre>"""))
    )
  }

  test(
    "Story L23: a reply that did not parse is a bad MODEL row with no cell, an error of its turn, and a ✗ step (9)"
  ) {
    val error   = "Missing required output field: text"
    val entries = (turn.take(4) :+ Entry.Unparsed(error, "Here are <two> cells.")) ++ turn.drop(8)
    val items   = Story.of(rowsOf(entries), calls.take(1))
    val t       = turnOf(items)
    // The step of the reply that did not parse has its policy call and the Unparsed, and no cell.
    t.steps.map(_.parts) match
      case Vector(Vector(Part.Model(Vector(x1), Some(unparsed))), Vector(Part.Model(Vector(), Some(acted)))) =>
        assertEquals((x1.id, unparsed.seq, acted.seq), ("x1", 4L, 6L))
      case other => fail(s"the parts of the steps: $other")
    val summary = Story.summary(t)
    assertEquals((summary.steps, summary.cells, summary.errors), (2, 0, 1))
    val html  = Story.html(SessionId("fake-session-1"), items, Start)
    val model = """<div class="r k-model bad"><span class="kind">MODEL</span><div class="sum">""" +
      s"The reply did not follow the field format · $error" +
      """<details><summary>reply</summary><pre>Here are &lt;two&gt; cells.</pre></details></div>""" +
      """<span class="n"></span>""" * 4 + "</div>"
    assert(html.contains(model), html)
    assert(html.indexOf("""<a class="xref" href="/s/fake-session-1/x/x1"""") < html.indexOf(model), html)
    assert(
      html.contains(
        """<span class="t">The reply did not follow the field format<span class="c"><span class="bad">✗</span> """ +
          s"$error</span></span>"
      ),
      html
    )
    assert(html.contains("""<span class="t">The reply</span>"""), html)
    // An Unparsed outside a turn, as on a page that starts in the middle of a turn, has its words only in the
    // trajectory.
    val alone =
      Story.html(SessionId("fake-session-1"), Story.of(rowsOf(Vector(Entry.Unparsed(error, ""))), Vector()), Start)
    val note = sectionOf(alone, 0L)
    assert(note.startsWith("""<section class="item other quiet""""), note)
    assert(!note.contains("c-only") && note.contains("<b>Reply not parsed</b>"), note)
  }

  test("Story L23: a reply shows its Markdown, a submitted value is a good end, and a failure is a bad end") {
    def endOf(outcome: TurnOutcome): String =
      Story.html(
        SessionId("fake-session-1"),
        Story.of(rowsOf(turn.dropRight(1) :+ Entry.TurnEnded(outcome)), Vector.empty),
        Start
      )
    val reply = endOf(TurnOutcome.Replied("FAKE **bold** `code`"))
    assert(reply.contains("""<div class="text md"><p>FAKE <strong>bold</strong> <code>code</code></p></div>"""), reply)
    val submitted = endOf(TurnOutcome.Submitted(Json.String("FAKE-VALUE")))
    assert(submitted.contains("""<span class="mk ok">✓</span>"""), submitted)
    assert(!submitted.contains("reply bad"), submitted)
    val failed = endOf(TurnOutcome.Failed("FAKE-WHY"))
    assert(
      failed.contains("""<span class="mk bad">✗</span>""") && failed.contains("""<div class="say reply bad">"""),
      failed
    )
  }

  test("Story L23: the page of a session opens on the chat view, has the toggle, and still holds the entries") {
    withRoot { root =>
      val (session, _) = fixture(root)
      val inspector    = Inspector.start(root, 0).fold(e => fail(e), identity)
      try
        val client            = HttpClient.newHttpClient()
        def get(path: String) =
          client.send(HttpRequest.newBuilder(URI.create(inspector.url + path)).GET().build(), BodyHandlers.ofString())
        val page = get(s"s/${session.value}").body()
        assert(page.contains("""<body class="mode-chat"""), page.take(2000))
        Vector("chat", "trajectory", "entries").foreach(m => assert(page.contains(s"""data-mode="$m""""), m))
        assert(page.contains("""id="story""""), page.take(2000))
        // The bar has a place for the totals of the turns, and a menu of the raw paths.
        assert(page.contains("""<span id="totals"></span>"""), page.take(2000))
        assert(page.contains("""<details class="files"><summary>Files</summary><div class="menu">"""), page.take(2000))
        // The Entries view is flat. Its Indent switch, off at the start, gives the indent of the tree, and the script
        // keeps the choice. A row has a dot of its kind, and no thick bar.
        assert(page.contains("""<label class="entries-only"><input type="checkbox" id="indent"> Indent</label>"""))
        assert(
          page.contains("body.indent .depth-1 .kind{padding-left:16px}") && !page.contains("\n.depth-1 "),
          page.take(4000)
        )
        assert(!page.contains("}.depth-1 ") && page.contains("body.classList.toggle('indent'"), page.take(4000))
        assert(page.contains(".kind-Input .kind::before{background:var(--good)}"), page.take(4000))
        assert(!page.contains("border-left:3px solid var(--good)"), page.take(4000))
        // The trajectory view and the Entries view use the whole width of the window, and the chat view keeps its
        // column.
        assert(page.contains("body.mode-trajectory #story,body.mode-entries #rows{max-width:none}"), page.take(4000))
        assert(page.contains("body.mode-chat #story{max-width:780px;margin:0 auto}"), page.take(4000))
        assert(page.contains(Html.escape(FirstMessage)), page.take(2000))
        assertEquals(seqsOf(page), turn.indices.map(_.toLong).toVector)
        val from1 = get(s"s/${session.value}/story?from=1")
        assertEquals(from1.statusCode(), 200)
        assert(from1.body().contains("""data-key="1""""), from1.body())
        assert(!from1.body().contains("""data-key="0""""), from1.body())
        assert(get(s"s/${session.value}/story?from=0").body().contains("""data-key="0""""))
        assertEquals(get(s"s/${session.value}/story?from=fake").statusCode(), 404)
      finally inspector.close()
    }
  }

  // ── L32: the paths of the views ──

  test("Story L32: each view of a session has its own path, and the page of a path opens on its view") {
    withRoot { root =>
      val (session, _) = fixture(root)
      val inspector    = Inspector.start(root, 0).fold(e => fail(e), identity)
      try
        val client            = HttpClient.newHttpClient()
        def get(path: String) =
          val uri = URI.create(inspector.url + path.stripPrefix("/"))
          client.send(HttpRequest.newBuilder(uri).GET().build(), BodyHandlers.ofString())
        val base  = s"/s/${session.value}"
        val paths = Vector("chat" -> base, "trajectory" -> s"$base/trajectory", "entries" -> s"$base/entries")
        paths.foreach { (mode, path) =>
          val reply = get(path)
          assertEquals(reply.statusCode(), 200, path)
          val page = reply.body()
          assert(page.contains(s"""<body class="mode-$mode """), page.take(2000))
          // Each button has the path of its view, and only the button of this view is on.
          paths.foreach { (other, to) =>
            val on = if other == mode then """ class="on"""" else ""
            assert(page.contains(s"""<button data-mode="$other" data-path="$to"$on>"""), s"$mode: $other")
          }
          // Only the trajectory opens the work of each turn.
          assert(page.contains("""<details class="work""""), page.take(3000))
          assertEquals(page.contains("""<details class="work" open>"""), mode == "trajectory", mode)
        }
        // A click puts the path of its view in the address bar, and the back button gives the view of the path.
        val page = get(base).body()
        assert(page.contains("history.pushState(null, '', b.dataset.path)"), page.takeRight(8000))
        assert(page.contains("addEventListener('popstate'"), page.takeRight(8000))
        assertEquals(get(s"$base/fake").statusCode(), 404)
        assertEquals(get("/s/fake-none/trajectory").statusCode(), 404)
      finally inspector.close()
    }
  }

  // ── L33: the folds of the trajectory ──

  test("Story L33: the trajectory has a button that opens or closes each fold, and each fold has the same chevron") {
    withRoot { root =>
      val (session, _) = fixture(root)
      val inspector    = Inspector.start(root, 0).fold(e => fail(e), identity)
      try
        val client = HttpClient.newHttpClient()
        val uri    = URI.create(inspector.url + s"s/${session.value}/trajectory")
        val page   = client.send(HttpRequest.newBuilder(uri).GET().build(), BodyHandlers.ofString()).body()
        // The button is in the bar, in the trajectory and in the Entries view (L34), and it starts as Expand all.
        assert(page.contains("""<button id="fold-all">Expand all</button>"""), page.take(3000))
        assert(page.contains("body.mode-chat #fold-all{display:none}"), page.take(8000))
        // It opens or closes the folds of the rows, and not the folds in the box of a prompt.
        assert(
          page.contains("story.querySelectorAll('details:not(.pbox details, .brief details)')"),
          page.takeRight(10000)
        )
        // Each fold has the same chevron: no marker of the browser, and no chevron of text.
        assert(page.contains("summary{list-style:none}summary::-webkit-details-marker{display:none}"), page.take(8000))
        assert(page.contains("""summary:not(.r)::before,summary.r .sum::before{content:"";"""), page.take(8000))
        Vector("▸", "▾").foreach(c => assert(!page.contains(s"""content:"$c"""), c))
      finally inspector.close()
    }
  }

  // ── L37: the totals of the trajectory ──

  property("Story L37: the totals are a monoid") {
    forAllNoShrink(someTotals, someTotals, someTotals) { (a, b, c) =>
      assertEquals((a ++ b) ++ c, a ++ (b ++ c))
      assertEquals(Totals.empty ++ a, a)
      assertEquals(a ++ Totals.empty, a)
    }
  }

  property("Story L37: the totals of one request are its facts, and a request with no reply has no other fact") {
    forAllNoShrink(plans) { plan =>
      val t = Totals.of(plan.exchange("x1", 0L, "policy", 0))
      if plan.open then assertEquals(t, Totals.empty.copy(requests = 1))
      else
        assertEquals((t.requests, t.millis), (1, plan.took))
        val (p, c) = plan.usage.getOrElse((0L, 0L))
        assertEquals((t.usages, t.input, t.output), (plan.usage.size, p, c))
        // The cached part counts only a request that gives its cached tokens.
        val hit = plan.usage.flatMap(_ => plan.cached)
        assertEquals((t.cached, t.cachedOf), hit.fold((0L, 0L))(h => (h, p)))
        assertEquals(t.cachedPercent, hit.filter(_ => p > 0L).map(h => 100.0 * h / p))
        // The speed counts the time after the first line, or the whole time of a reply with no first line.
        val decode = plan.took - plan.first.getOrElse(0L)
        val speedy = plan.usage.isDefined && c > 0L && decode > 0L
        assertEquals((t.decoded, t.decodeMillis), if speedy then (c, decode) else (0L, 0L))
        assertEquals(t.speed, Option.when(speedy)(c * 1000.0 / decode))
    }
  }

  property("Story L37: the totals of the items, of a turn and of a step are the totals of their requests") {
    val journal   = Gen.frequency(3 -> Gen.listOf(entry(text)).map(_.toVector), 1 -> Gen.const(turn))
    val predictor = Gen.oneOf("policy", "compress", "merge", "shorten", "subQuery", "none")
    forAllNoShrink(journal, Gen.listOf(Gen.zip(Gen.choose(-1L, 40L), predictor, plans))) { (entries, raw) =>
      val exchanges = raw.toVector.zipWithIndex.map { case ((after, p, plan), i) => plan.exchange(s"x$i", after, p, i) }
      val items     = Story.of(rowsOf(entries), exchanges)
      val all       = Totals.sum(exchanges.map(Totals.of))
      assertEquals(Totals.sum(items.map(_.totals)), all)
      items.collect { case Item.OfTurn(t) => t }.foreach { t =>
        assertEquals(t.totals, Totals.sum(t.lead.flatMap(_.exchanges).map(Totals.of) ++ t.steps.map(_.totals)))
        assertEquals(Story.summary(t).totals, t.totals)
        t.steps.foreach(s => assertEquals(s.totals, Totals.sum(s.parts.flatMap(_.exchanges).map(Totals.of))))
      }
      // The page adds up the `data-t` of its items, so their sum must be the totals of the requests.
      val html  = Story.html(SessionId("fake-session-1"), items, Start)
      val added = DataT.findAllMatchIn(html).map(_.group(1).split(' ').toVector.map(_.toLong))
        .foldLeft(Vector.fill(9)(0L))((a, b) => a.zip(b).map(_ + _))
      val parts = Vector(all.requests.toLong, all.usages.toLong, all.millis, all.input, all.output, all.cached) ++
        Vector(all.cachedOf, all.decoded, all.decodeMillis)
      assertEquals(added, parts)
    }
  }

  test("Story L37: the heads of the steps, the TURN row, the MEMORY row and the TOTAL row give their totals") {
    val items = Story.of(rowsOf(turn), calls)
    val html  = Story.html(SessionId("fake-session-1"), items, Start)
    // Step 2 has the policy call x1 and the summary call x2, and step 3 has the policy call x3.
    assert(html.contains(s"""· 5.0 s · 2 requests</div>${cells("1.7 s", "1,300 → 150", "71%", "100 tok/s")}"""), html)
    assert(html.contains(s"""· 2.0 s · 1 request</div>${cells("600 ms", "1,200 → 30", "92%", "50 tok/s")}"""), html)
    val turnTotals = cells("2.3 s", "2,500 → 180", "81%", "86 tok/s")
    assert(
      html.contains(
        s"""<div class="traj t-only"><div class="r k-turn"><span class="kind">TURN</span>""" +
          s"""<div class="sum">2 steps · 3 requests</div>$turnTotals</div>"""
      ),
      html
    )
    // A memory row gives the totals of its requests, with the cached part and the speed.
    assert(html.contains(s"""</span></div>${cells("500 ms", "300 → 50", "0%", "100 tok/s")}</div>"""), html)
    // The line of the work gives the tokens of each request of the turn, and the summary call is one of them.
    assert(html.contains("""1 call · 2.5k → 180 tokens</summary>"""), html)
    assertEquals(
      Story.totalRow(items),
      s"""<div class="r totals" id="page-totals"><span class="kind">TOTAL</span>""" +
        s"""<div class="sum">1 turn · 2 steps · 3 requests</div>$turnTotals</div>"""
    )
  }

  test("Story L37: the trajectory has the TOTAL row, and the script adds up the totals of the items again") {
    withRoot { root =>
      val (session, _) = fixture(root)
      val inspector    = Inspector.start(root, 0).fold(e => fail(e), identity)
      try
        val client = HttpClient.newHttpClient()
        val uri    = URI.create(inspector.url + s"s/${session.value}/trajectory")
        val page   = client.send(HttpRequest.newBuilder(uri).GET().build(), BodyHandlers.ofString()).body()
        // The fixture has one turn of two steps, a stream with no usage in the turn, and an open request after it.
        val head = """<div class="r totals" id="page-totals"><span class="kind">TOTAL</span>"""
        assert(page.contains(s"""$head<div class="sum">1 turn · 2 steps · 2 requests</div>"""), page.take(3000))
        assert(page.indexOf(head) > page.indexOf("""<div class="r cols">"""), page.take(3000))
        assert(page.contains("body:not(.mode-trajectory) #story .totals{display:none}"), page.take(8000))
        assert(page.contains("story.querySelectorAll('.item[data-t]')"), page.takeRight(10000))
      finally inspector.close()
    }
  }
