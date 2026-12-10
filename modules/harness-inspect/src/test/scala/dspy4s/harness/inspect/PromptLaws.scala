package dspy4s.harness.inspect

import dspy4s.core.contracts.{DspyError, DynamicValues, History, LmTransportError, RuntimeContext}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.core.prompt.Doc
import dspy4s.harness.{ApiText, Harness, HarnessEffects, HarnessEnv, Models, PolicyAdapter, PolicyInput}
import dspy4s.harness.host.HostSupport.withRoot
import dspy4s.harness.host.{ExchangeFile, SessionFile}
import dspy4s.harness.kernel.*
import dspy4s.lm.contracts.LmMode
import dspy4s.lm.providers.{HttpResponse, HttpStreamResponse, HttpTransport, OpenAiClient, OpenAiLanguageModel}
import dspy4s.programs.strategies.Predict
import zio.blocks.schema.json.Json

import java.net.URI
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.{HttpClient, HttpRequest}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files

import InspectorLaws.{Markup, Start}

/** The laws of the prompt of a session (docs/code-harness/OBSERVABILITY.md, 5.8 and L24). */
class PromptLaws extends munit.FunSuite:

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  // ── Helpers ──

  private val api = Harness.apiReference(HarnessEnv.taskMode)

  private val input = PolicyInput(
    "FAKE-TASK\nFAKE-TASK-LINE-2",
    ApiText.of(HarnessEnv.taskMode),
    "FAKE-MEMORY",
    "FAKE-STATUS",
    "FAKE-OBSERVATION",
    History.empty
  )

  /** A transport that keeps the body of each request, and gives a reply of the policy with no code. */
  private final class Kept extends HttpTransport:
    var bodies: Vector[String] = Vector.empty

    override def sendJson(url: String, headers: Map[String, String], body: String): Either[DspyError, HttpResponse] =
      bodies = bodies :+ body
      val reply = Json.Object("choices" -> Json.Array(Json.Object(
        "index"   -> Json.Number(0),
        "message" -> Json.Object(
          "role"    -> Json.String("assistant"),
          "content" -> Json.String(Models.policy("FAKE-DONE", None))
        ),
        "finish_reason" -> Json.String("stop")
      )))
      Right(HttpResponse(200, Map.empty, reply.print))

    override def streamSse(url: String, headers: Map[String, String], body: String)
        : Either[DspyError, HttpStreamResponse] = Left(LmTransportError("FAKE: no stream"))

  /** The exact body of one call to the policy of the harness with `input`, as the OpenAI client sends it. */
  private def bodyOf(input: PolicyInput[String], effort: Option[String] = None): String =
    val kept    = Kept()
    val client  = OpenAiClient(apiKey = "", baseUrl = "http://test.invalid/v1", transport = kept)
    val options = DynamicValues.record(effort.toVector.map(e => "reasoning_effort" -> DynamicValues.string(e))*)
    val model   = OpenAiLanguageModel("fake-model", LmMode.Chat, client, defaultOptions = options)
    RuntimeEnvironment.withSettings(RuntimeContext(lm = Some(model))) {
      given RuntimeContext = PolicyAdapter.around(RuntimeEnvironment.current)
      val leaf             = Predict(Harness.policySignature[String](Harness.policyInstructions), name = Some("policy"))
      leaf(input).fold(e => fail(e.message), identity): Unit
    }
    kept.bodies.headOption.getOrElse(fail("no request"))

  private def exchange(id: String, after: Long, body: String, predictor: String = "policy"): Exchange =
    Exchange(
      0,
      Json.Object(
        "kind"      -> Json.String("request"),
        "id"        -> Json.String(id),
        "after"     -> Json.Number(after),
        "predictor" -> Json.String(predictor),
        "at"        -> Json.Number(Start),
        "url"       -> Json.String("http://test.invalid/v1/chat/completions"),
        "stream"    -> Json.Boolean(false),
        "body"      -> Json.String(body)
      ),
      None
    )

  private def promptOf(body: String): Prompt = Prompt.of(exchange("x", 3L, body)).getOrElse(fail(s"no prompt: $body"))

  // ── The parts ──

  test("Prompt L24: a request of the policy has its instructions, its task and its API, and no memory") {
    val body   = bodyOf(input)
    val prompt = promptOf(body)
    assertEquals(prompt.fields, Vector("task" -> input.task, "apiReference" -> api))
    assert(prompt.inSystem, prompt.toString)
    assert(prompt.instructions.startsWith("Your input fields are:"), prompt.instructions)
    assert(prompt.instructions.contains(Harness.policyInstructions), prompt.instructions)
    assert(prompt.instructions.endsWith(PolicyAdapter.FixedHeader), prompt.instructions)
    Vector("FAKE-TASK", "FAKE-MEMORY", "FAKE-STATUS").foreach(fake =>
      assert(!prompt.instructions.contains(fake), fake)
    )
    assertEquals(prompt.option("model"), Some(Json.String("fake-model")))
    assertEquals(prompt.url, "http://test.invalid/v1/chat/completions")
    assertEquals(Prompt.memoryField(exchange("x", 3L, body)), Some(input.memory))
    assert(Prompt.memoryFirst(exchange("x", 3L, body)), body)
    val responses = Json.parse(body).toOption.flatMap(Exchanges.field(_, "messages")).map { messages =>
      val items = messages.elements.toVector.map { message =>
        val role    = Exchanges.text(message, "role").getOrElse(fail("no role"))
        val content = Chat.contentOf(message).map(t =>
          Json.Object("type" -> Json.String("input_text"), "text" -> Json.String(t))
        )
        Json.Object("role" -> Json.String(role), "content" -> Json.Array(content*))
      }
      Json.Object("input" -> Json.Array(items*)).print
    }.getOrElse(fail("no messages"))
    assertEquals(Prompt.memoryField(exchange("x", 3L, responses)), Some(input.memory))
  }

  test("Prompt L24: the memory comes from the start of the first user message, and from a journal before 2026-12-09") {
    val objective = "Your input fields are:\n[[ ## task ## ]]\n{task}\n\n[[ ## completed ## ]]\nFAKE-OBJECTIVE\n\n" +
      s"${PolicyAdapter.FixedHeader}\n\n[[ ## task ## ]]\nFAKE-TASK\n\n[[ ## apiReference ## ]]\nFAKE-API"
    def body(system: String, users: String*): String =
      val steps = users.init.flatMap(text =>
        Vector(
          Json.Object("role" -> Json.String("user"), "content"      -> Json.String(text)),
          Json.Object("role" -> Json.String("assistant"), "content" -> Json.String("FAKE-STEP"))
        )
      )
      val messages = Json.Object("role" -> Json.String("system"), "content" -> Json.String(system)) +: steps :+
        Json.Object("role" -> Json.String("user"), "content" -> Json.String(users.last))
      Json.Object("model" -> Json.String("fake-model"), "messages" -> Json.Array(messages*)).print
    val status = "[[ ## status ## ]]\nFAKE-STATUS"
    // Now: at the start of the first user message, also when it is a step of the history.
    val now = body(objective, "[[ ## memory ## ]]\nFAKE-NEW\n\n[[ ## observation ## ]]\nFAKE-EARLIER", status)
    assertEquals(Prompt.memoryField(exchange("x", 3L, now)), Some("FAKE-NEW"))
    assert(Prompt.memoryFirst(exchange("x", 3L, now)))
    assertEquals(promptOf(now).fields, Vector("task" -> "FAKE-TASK", "apiReference" -> "FAKE-API"))
    def place(body: String): String =
      val mark = PromptMark(exchange("x", 3L, body), promptOf(body), None, None)
      PromptView.html(SessionId("fake-session-1"), mark)
    val first = "memory at the start of the first user message"
    assert(place(now).contains(first), place(now))
    // Before 2026-12-09: at the end of the system message, right after the API reference.
    val before = body(s"$objective\n\n[[ ## memory ## ]]\nFAKE-OLD", status)
    assertEquals(Prompt.memoryField(exchange("x", 3L, before)), Some("FAKE-OLD"))
    assert(!Prompt.memoryFirst(exchange("x", 3L, before)))
    assert(!place(before).contains(first) && place(before).contains("at the end of the system message"), place(before))
    // A marker of the memory after the start of the first user message is a part of another field.
    val inside = body(objective, s"[[ ## observation ## ]]\nFAKE-EARLIER\n[[ ## memory ## ]]\nFAKE-NOT", status)
    assertEquals(Prompt.memoryField(exchange("x", 3L, inside)), Some(""))
    assert(!Prompt.memoryFirst(exchange("x", 3L, inside)))
  }

  test("Prompt L24: only the instructions, the task, the API, the URL and the options make a change") {
    val prompt = promptOf(bodyOf(input))
    // The memory, the status and the observation change at each turn or step, so they make no change.
    val turn = input.copy(memory = "FAKE-OTHER-MEMORY", status = "FAKE-OTHER-STATUS", observation = "FAKE-OTHER")
    assertEquals(promptOf(bodyOf(turn)).changes(prompt), Vector.empty)
    assertEquals(promptOf(bodyOf(input.copy(memory = ""))).changes(prompt), Vector.empty)
    assertEquals(promptOf(bodyOf(input.copy(task = "FAKE-NEW-TASK"))).changes(prompt), Vector("task"))
    val effort = promptOf(bodyOf(input, effort = Some("low")))
    assertEquals(effort.changes(prompt), Vector("reasoning_effort"))
    assertEquals(prompt.changes(effort), Vector("reasoning_effort"))
  }

  test("Prompt L24: fixed fields in the last user message come from it, and the instructions are the system message") {
    val system = "Your input fields are:\n[[ ## task ## ]]\n{task}\n\n[[ ## completed ## ]]\nFAKE-OBJECTIVE"
    val user   = "[[ ## task ## ]]\nFAKE-TASK\n\n[[ ## apiReference ## ]]\nFAKE-API\n\n[[ ## memory ## ]]\nFAKE-MEMORY" +
      "\n\n[[ ## status ## ]]\nFAKE-STATUS"
    val body = Json.Object(
      "model"    -> Json.String("fake-model"),
      "messages" -> Json.Array(
        Json.Object("role" -> Json.String("system"), "content"    -> Json.String(system)),
        Json.Object("role" -> Json.String("user"), "content"      -> Json.String("FAKE-EARLIER")),
        Json.Object("role" -> Json.String("assistant"), "content" -> Json.String("FAKE-STEP")),
        Json.Object("role" -> Json.String("user"), "content"      -> Json.String(user))
      )
    ).print
    val prompt = promptOf(body)
    assertEquals(prompt.fields, Vector("task" -> "FAKE-TASK", "apiReference" -> "FAKE-API"))
    assertEquals(prompt.instructions, system)
    assert(!prompt.inSystem, prompt.toString)
    assertEquals(Prompt.memoryField(exchange("x", 3L, body)), Some("FAKE-MEMORY"))
    assertEquals(Prompt.of(exchange("x", 3L, "FAKE-NOT-JSON")), None)
    assertEquals(Prompt.of(exchange("x", 3L, """{"model":"fake-model"}""")), None)
  }

  // ── The API ──

  test("Prompt L24: the calls of the API reference of a mode have their signatures and their comments") {
    val calls = promptOf(bodyOf(input)).calls
    assert(calls.size >= 10, calls.toString)
    val flat = api.replaceAll("\\s+", " ")
    calls.foreach { c =>
      assert(c.signature.startsWith(s"def ${c.name}"), c.toString)
      assert(flat.contains(c.signature + " ="), c.toString)
      assert(c.doc.nonEmpty && !c.doc.contains("/**") && !c.doc.contains("*/"), c.toString)
    }
    Vector("println", "read", "store", "zoom").foreach(name => assert(calls.exists(_.name == name), name))
  }

  test("Prompt L24: a signature ends at the = of its body, also over lines and after a default value") {
    val source = """trait Files:
        |  def read(path: String): String
        |
        |@assumeSafe object api:
        |  /** Prints `value`. A second sentence.
        |    */
        |  def println(value: Any): Unit = scala.Console.println(value)
        |
        |  def spawn(command: String, report: Boolean = false)(using f: Files^): String = f.spawn(command, report)
        |
        |  /** Many lines. */
        |  def input[A](name: String)(
        |      using d: Data[A]
        |  ): A =
        |    d.decode(name) match
        |      case Right(value) => value
        |      case Left(error)  => throw error
        |
        |  def pick(f: Int => Int, s: String = "a=b"): Int => Int = f
        |
        |  private def hidden(): Unit = ()
        |
        |object other:
        |  def outside(): Unit = ()
        |""".stripMargin
    assertEquals(
      Prompt.calls(source),
      Vector(
        ApiCall("println", "def println(value: Any): Unit", "Prints `value`. A second sentence."),
        ApiCall("spawn", "def spawn(command: String, report: Boolean = false)(using f: Files^): String", ""),
        ApiCall("input", "def input[A](name: String)( using d: Data[A] ): A", "Many lines."),
        ApiCall("pick", """def pick(f: Int => Int, s: String = "a=b"): Int => Int""", "")
      )
    )
    assertEquals(Prompt.calls(source).head.about, "Prints `value`.")
    assertEquals(Prompt.calls("trait Files:\n  def read(path: String): String"), Vector.empty)
  }

  // ── The new prompts ──

  test("Prompt L24: a call has a new prompt when it is the first, or when its prompt differs from the call before") {
    val calls = Vector(
      exchange("x1", 3L, bodyOf(input)),
      exchange("x2", 8L, bodyOf(input.copy(memory = "FAKE-TURN-2"))),
      exchange("x3", 12L, "FAKE-NOT-JSON"),
      exchange("x4", 15L, bodyOf(input.copy(task = "FAKE-TASK-2"))),
      exchange("x5", 19L, bodyOf(input.copy(task = "FAKE-TASK-2", memory = "FAKE-TURN-4"))),
      exchange("x6", 23L, bodyOf(input.copy(task = "FAKE-TASK-2"), effort = Some("low")))
    )
    def ids(found: Vector[(Exchange, Prompt, Option[(Exchange, Prompt)])]) =
      found.map((x, _, before) => (x.id, before.map(_._1.id)))
    assertEquals(
      ids(Prompt.starts(calls, None)),
      Vector(("x1", None), ("x4", Some("x2")), ("x6", Some("x5")))
    )
    // With the call before them, the first calls have a new prompt only when their prompt changed.
    assertEquals(ids(Prompt.starts(calls.drop(1), Some(calls.head))), Vector(("x4", Some("x2")), ("x6", Some("x5"))))
    assertEquals(ids(Prompt.starts(calls.drop(3), Some(calls(1)))), Vector(("x4", Some("x2")), ("x6", Some("x5"))))
    assertEquals(ids(Prompt.starts(calls.drop(4), Some(calls(3)))), Vector(("x6", Some("x5"))))
    assert(!Prompt.policy(exchange("x7", 3L, "{}", predictor = "compress")))
  }

  // ── The view ──

  test("Prompt L24: the row of a prompt has the tabs of its parts, opens on the instructions, and escapes each text") {
    val prompt = promptOf(bodyOf(input.copy(task = s"FAKE-TASK $Markup")))
    val html   = PromptView.html(SessionId("fake-session-1"), PromptMark(exchange("x1", 3L, ""), prompt, None, None))
    assert(html.contains("SYSTEM") && html.contains("<b>The prompt</b>"), html.take(600))
    Vector("instructions", "field-task", "field-apiReference", "settings").foreach(tab =>
      assert(html.contains(s"""data-ptab="$tab""""), tab)
    )
    assert(!html.contains("data-ptab=\"changes\""), html.take(600))
    assert(html.contains("""data-pview="instructions">"""), html.take(600))
    assert(html.contains("""data-pview="settings" hidden>"""), html.take(600))
    assert(html.contains(s"API (${prompt.calls.size})"), html.take(600))
    // The HTTP row of the call gives its exchange link (L29).
    assert(!html.contains("<dt>request</dt>"), html)
    assert(!html.contains("""href="/s/fake-session-1/x/x1""""), html)
    assert(!html.contains(Markup), html)
    assert(html.contains(Html.escape(Markup)), html)
    // A field of another name shows its text, escaped.
    val other = Prompt("FAKE-INSTRUCTIONS", Vector("other" -> Markup), Vector.empty, "http://test.invalid", true)
    val box   = PromptView.html(SessionId("fake-session-1"), PromptMark(exchange("x1", 3L, ""), other, None, None))
    assert(!box.contains(Markup) && box.contains(Html.escape(Markup)), box)
  }

  test("Prompt L24: the Task tab shows the task as Markdown, and a button shows its raw text") {
    val prompt = promptOf(bodyOf(input.copy(task = "## Why\n\n- **A** `x`\n\n```scala\nval y = 1\n```")))
    val task   = prompt.field("task").getOrElse(fail(s"no task in $prompt"))
    val html   = PromptView.html(SessionId("fake-session-1"), PromptMark(exchange("x1", 3L, ""), prompt, None, None))
    val view   = """(?s)<div class="pview" data-pview="field-task" hidden>(.*?)</div><div class="pview" """.r
      .findFirstMatchIn(html).map(_.group(1)).getOrElse(fail(s"no task view in ${html.take(600)}"))
    assert(
      view.contains(
        """<button data-form="markdown" class="on">Markdown</button><button data-form="raw">Raw</button>"""
      ),
      view
    )
    assert(view.contains(s"""<div class="md ptask" data-form-view="markdown">${Markdown.html(task)}</div>"""), view)
    assert(view.contains(s"""<pre class="ptext" data-form-view="raw" hidden>${Html.escape(task)}</pre>"""), view)
    assert(view.contains("<h4>Why</h4>") && view.contains("""<span class="t-keyword">val</span>"""), view)
    // The page has the handler of the two buttons.
    assert(Html.page("FAKE-TITLE", "FAKE-NONCE", "").contains("closest('button[data-form]')"))
  }

  test("Prompt L27: the Instructions tab shows the parts of a real request, and a button shows its raw text") {
    val prompt = promptOf(bodyOf(input))
    val parts  = Instructions.parse(prompt.instructions).getOrElse(fail(s"no parts in ${prompt.instructions}"))
    assertEquals(parts.inputs.map(_.name), Vector("task", "apiReference", "memory", "status", "observation", "history"))
    assertEquals(parts.inputs.last.kind, "History")
    // With no effort of the model, the signature has a reasoning field too.
    assertEquals(parts.outputs.map(_.name).takeRight(2), Vector("text", "code"))
    assertEquals(parts.markers.map(_._1), (parts.inputs ++ parts.outputs).map(_.name) :+ "completed")
    assert(parts.objective.startsWith(Harness.policyInstructions.trim.linesIterator.next().trim), parts.objective)
    assertEquals(parts.rest, PolicyAdapter.FixedHeader)
    val html = PromptView.html(SessionId("fake-session-1"), PromptMark(exchange("x1", 3L, ""), prompt, None, None))
    val view = """(?s)<div class="pview" data-pview="instructions">(.*?)</div><div class="pview" """.r
      .findFirstMatchIn(html).map(_.group(1)).getOrElse(fail(s"no instructions in ${html.take(600)}"))
    assert(view.contains("""<button data-form="parts" class="on">Parts</button><button data-form="raw">Raw</button>"""))
    assert(view.contains(s"""<div class="pinstr" data-form-view="parts">${Instructions.html(parts)}</div>"""), view)
    assert(view.contains("""<pre class="ptext" data-form-view="raw" hidden>"""), view)
    assert(view.contains("""<span class="mk">[[ ## task ## ]]</span>"""), view)
    // Instructions with no parts show their text only.
    val other = Prompt("FAKE-INSTRUCTIONS", Vector.empty, Vector.empty, "http://test.invalid", true)
    val plain = PromptView.html(SessionId("fake-session-1"), PromptMark(exchange("x1", 3L, ""), other, None, None))
    assert(plain.contains("""line.</p><pre class="ptext">FAKE-INSTRUCTIONS</pre>"""), plain)
    assert(!plain.contains("data-form="), plain)
  }

  test("Prompt L27: the system message on the page of an exchange shows its parts and its fixed fields") {
    val body   = bodyOf(input.copy(task = s"FAKE-TASK **$Markup**"))
    val system = Json.parse(body).toOption.flatMap(Exchanges.field(_, "messages")).flatMap(_.elements.headOption)
      .map(m => Chat.contentOf(m).mkString("\n")).getOrElse(fail(s"no system message in $body"))
    val (head, fixed) = Instructions.split(system)
    val parts         = Instructions.parse(head).getOrElse(fail(s"no parts in $head"))
    // The memory is at the start of the first user message (PROMPT_PARTS.md, 4.4, 2026-12-09).
    assertEquals(fixed.map(_._1), Vector("task", "apiReference"))
    val html = Chat.html(exchange("x1", 3L, body))
    // The head of the card is the head of a user card: the role with its dot, the count of the lines, and the buttons.
    val lines = Story.plural(system.linesIterator.size.toLong, "line")
    assert(
      html.contains(
        s"""<details class="msg role-system" data-forms><summary><span class="role">system</span>""" +
          s"""<span class="lines"> · $lines</span>${Html.forms("parts" -> "Parts", "raw" -> "Raw")}</summary>""" +
          """<div class="parts" data-form-view="parts">"""
      ),
      html.take(600)
    )
    assert(html.contains(Instructions.html(parts)), html.take(600))
    assert(html.contains("<h3>The fixed fields</h3>"), html.take(600))
    fixed.foreach((name, value) => assert(html.contains(Instructions.fieldHtml(name, value)), name))
    assert(html.contains(s"""<div class="text" data-form-view="raw" hidden>${Html.escape(system)}</div>"""), html)
    assert(!html.contains(Markup), html)
    // The buttons of a box with data-forms switch its views, and a button in the head of a card does not close it.
    val page = Html.page("FAKE-TITLE", "FAKE-NONCE", "")
    assert(page.contains("form.closest('[data-forms], .pview')") &&
      page.contains("if (form) {\n    ev.preventDefault();"))
    // A system message with no parts keeps its text.
    val bare = """{"messages":[{"role":"system","content":"FAKE-SYSTEM"}]}"""
    assert(
      Chat.html(exchange("x2", 3L, bare)).contains(
        """<details class="msg role-system"><summary><span class="role">system</span><span class="lines"> · 1 line</span>""" +
          """</summary><div class="text">FAKE-SYSTEM</div>"""
      )
    )
  }

  test("Prompt L28: the user message and the reply on the page of an exchange show their fields") {
    val body = bodyOf(input.copy(observation = s"FAKE-OBSERVATION $Markup"))
    val last = Json.parse(body).toOption.flatMap(Exchanges.field(_, "messages")).flatMap(_.elements.lastOption)
      .getOrElse(fail(s"no message in $body"))
    val user   = Chat.contentOf(last).mkString("\n")
    val fields = Framed.parse(user).getOrElse(fail(s"no fields in $user"))
    // With no step before it, the last user message is the first, so the memory starts it.
    assertEquals(fields.fields.map(_._1), Vector("memory", "status", "observation"))
    assert(fields.rest.startsWith("Respond with the corresponding output fields"), fields.rest)
    val answer     = Models.policy("FAKE-DONE **ok**", Some("val n = 1"))
    val completion = Json.Object("choices" -> Json.Array(Json.Object(
      "index"         -> Json.Number(0),
      "message"       -> Json.Object("role" -> Json.String("assistant"), "content" -> Json.String(answer)),
      "finish_reason" -> Json.String("stop")
    )))
    val reply = Json.Object(
      "kind"   -> Json.String("reply"),
      "id"     -> Json.String("x1"),
      "at"     -> Json.Number(Start + 1000L),
      "status" -> Json.Number(200),
      "body"   -> Json.String(completion.print),
      "end"    -> Json.String("done")
    )
    val html                                              = Chat.html(exchange("x1", 3L, body).copy(reply = Some(reply)))
    val buttons                                           = Html.forms("fields" -> "Fields", "raw" -> "Raw")
    def framed(role: String, text: String, parts: Framed) =
      s"""<div class="msg role-$role" data-forms><div class="mhead"><div class="role">$role</div>$buttons</div>""" +
        s"""<div class="framed" data-form-view="fields">${Framed.html(parts)}</div>""" +
        s"""<div class="text" data-form-view="raw" hidden>${Html.escape(text)}</div></div>"""
    assert(html.contains(framed("user", user, fields)), html)
    val parts = Framed.parse(answer).getOrElse(fail(s"no fields in $answer"))
    assertEquals(parts.fields.map(_._1), Vector("reasoning", "text", "code"))
    assert(parts.completed, parts.toString)
    assert(html.contains(framed("assistant", answer, parts)), html)
    assert(html.contains("<strong>ok</strong>") && html.contains("""<span class="t-keyword">val</span>"""), html)
    assert(!html.contains(Markup), html)
  }

  test("Prompt L26: the API tab gives the Scala source and each signature with the colors of Scala") {
    val tokens = Highlight.source(api)
    val prompt = promptOf(bodyOf(input))
    prompt.calls.foreach(c => assert(tokens.contains(Token(Tint.Def, c.name)), s"${c.name} is not a definition"))
    assert(tokens.exists(t => t.tint == Tint.Comment && t.text.startsWith("/**")), tokens.take(40).toString)
    val html   = PromptView.html(SessionId("fake-session-1"), PromptMark(exchange("x1", 3L, ""), prompt, None, None))
    val source = """(?s)<summary>The Scala source</summary><pre class="ptext">(.*?)</pre></details>""".r
      .findFirstMatchIn(html).map(_.group(1)).getOrElse(fail(s"no source in ${html.take(600)}"))
    assertEquals(source, Highlight.sourceHtml(api))
    assert(source.contains("""<span class="t-keyword">def</span> <span class="t-def">read</span>("""), source)
    assert(html.contains("""<pre><span class="t-keyword">def</span> <span class="t-def">read</span>("""), html)
  }

  test("Prompt L24: the row of a changed prompt names the parts, opens on their diff, and links to the two calls") {
    val before = promptOf(bodyOf(input))
    val after  = promptOf(bodyOf(input.copy(task = "FAKE-TASK\nFAKE-NEW-LINE")))
    val mark   = PromptMark(exchange("x4", 15L, ""), after, Some((exchange("x2", 8L, ""), before)), None)
    val html   = PromptView.html(SessionId("fake-session-1"), mark)
    assert(html.contains("<b>The prompt changed:</b> task"), html.take(600))
    assert(html.contains("""data-pview="changes">"""), html)
    assert(html.contains("""data-pview="instructions" hidden>"""), html)
    assert(html.contains("""<span class="d del">- FAKE-TASK-LINE-2</span>"""), html)
    assert(html.contains("""<span class="d add">+ FAKE-NEW-LINE</span>"""), html)
    assert(html.contains("""href="/s/fake-session-1/x/x4?against=x2""""), html)
    // The text names the earlier call by its number, as its HTTP row does (L29).
    assert(html.contains("""Against the prompt of <a href="/s/fake-session-1/x/x2">exchange 1</a>."""), html)
  }

  // ── The record of the parts (L36) ──

  /** A record of the task of `input`, with three labeled parts. */
  private def recorded: PromptField =
    HarnessEffects.field(
      "task",
      Doc.text("FAKE-TASK").label("folder") +/
        Doc.join("")(Doc.text("FAKE-TASK-"), Doc.text("LINE-2").label("line")).label("shell")
    )

  /** The view of the Task tab in the HTML of a prompt. */
  private def taskView(html: String): String =
    """(?s)<div class="pview" data-pview="field-task" hidden>(.*?)</div><div class="pview" """.r
      .findFirstMatchIn(html).map(_.group(1)).getOrElse(fail(s"no task view in ${html.take(600)}"))

  test("Prompt L36: with a record of its parts, the Task tab opens on the parts, and a note names the record") {
    // The inspector reads the parts of the task from the journal (docs/code-harness/PROMPT_PARTS.md, 4.5).
    val prompt = promptOf(bodyOf(input))
    assertEquals(recorded.text, input.task)
    val mark = PromptMark(exchange("x1", 3L, ""), prompt, None, None, Some(PromptRecord(5L, Vector(recorded))))
    val view = taskView(PromptView.html(SessionId("fake-session-1"), mark))
    assert(
      view.contains(
        """<button data-form="parts" class="on">Parts</button><button data-form="markdown">Markdown</button>""" +
          """<button data-form="raw">Raw</button>"""
      ),
      view
    )
    assert(view.contains("The task of the request is the text of the record #5, with 3 labeled parts."), view)
    assert(view.contains("""<details class="ppart" style="--depth:0"><summary><code>folder</code>"""), view)
    assert(view.contains("""<details class="ppart" style="--depth:1"><summary><code>shell / line</code>"""), view)
    assert(view.contains("""<pre class="ptext">LINE-2</pre>"""), view)
    assert(view.contains("""<div class="md ptask" data-form-view="markdown" hidden>"""), view)
  }

  test("Prompt L36: a record with another text gives a warning, and no record or no parts keep the Markdown view") {
    val prompt                                     = promptOf(bodyOf(input))
    def view(record: Option[PromptRecord]): String =
      taskView(PromptView.html(
        SessionId("fake-session-1"),
        PromptMark(exchange("x1", 3L, ""), prompt, None, None, record)
      ))
    val other = view(Some(PromptRecord(5L, Vector(recorded.copy(text = "FAKE-OTHER")))))
    assert(
      other.contains("""<p class="note warn">The task of the request differs from the text of the record #5.</p>"""),
      other
    )
    val none = view(None)
    assert(none.contains("The journal has no record of the parts of this task."), none)
    assert(!none.contains("data-form=\"parts\"") &&
      none.contains("""<div class="md ptask" data-form-view="markdown">"""))
    val plain = view(Some(PromptRecord(5L, Vector(recorded.copy(parts = Vector.empty)))))
    assert(plain.contains("with no labeled parts") && !plain.contains("data-form=\"parts\""), plain)
  }

  // ── The calls from the record of the API reference (docs/signatures/PROMPT_FORMS.md, 7.8, step 3) ──

  /** The record of the API reference of `input`, as the effects of a policy call make it. */
  private def recordedApi: PromptField =
    HarnessEffects.field("apiReference", ApiText.render.render(ApiText.of(HarnessEnv.taskMode)))

  /** The view of the API tab in the HTML of a prompt. */
  private def apiView(html: String): String =
    """(?s)<div class="pview" data-pview="field-apiReference" hidden>(.*?)</div><div class="pview" """.r
      .findFirstMatchIn(html).map(_.group(1)).getOrElse(fail(s"no API view in ${html.take(600)}"))

  test(
    "Prompt: the calls from the record of the API reference are the calls of its text, and a note names the record"
  ) {
    val prompt = promptOf(bodyOf(input))
    assertEquals(recordedApi.text, api)
    val mark = PromptMark(exchange("x1", 3L, ""), prompt, None, None, Some(PromptRecord(5L, Vector(recordedApi))))
    assertEquals(mark.calls, prompt.calls)
    assert(mark.calls.nonEmpty, mark.calls.toString)
    assertEquals(Prompt.recordedCalls(recordedApi), Prompt.calls(api))
    val view = apiView(PromptView.html(SessionId("fake-session-1"), mark))
    assert(view.contains("The API reference of the request is the text of the record #5, with "), view)
    val none =
      apiView(PromptView.html(SessionId("fake-session-1"), PromptMark(exchange("x1", 3L, ""), prompt, None, None)))
    assert(none.contains("The journal has no record of the parts of this API reference."), none)
  }

  test("Prompt: a record with no calls of object api gives no calls, and a record with no parts keeps the parse") {
    val prompt = promptOf(bodyOf(input))
    val other  = recordedApi.copy(parts = recordedApi.parts.filterNot(_.path.contains("api")))
    assertEquals(
      PromptMark(exchange("x1", 3L, ""), prompt, None, None, Some(PromptRecord(5L, Vector(other)))).calls,
      Vector.empty
    )
    val plain = recordedApi.copy(parts = Vector.empty)
    assertEquals(
      PromptMark(exchange("x1", 3L, ""), prompt, None, None, Some(PromptRecord(5L, Vector(plain)))).calls,
      prompt.calls
    )
  }

  test("Prompt L36: the Changes tab names the labeled parts of the task that changed") {
    val before = promptOf(bodyOf(input))
    val now    =
      HarnessEffects.field("task", Doc.text("FAKE-TASK").label("folder") +/ Doc.text("FAKE-NEW-LINE").label("shell"))
    val after = promptOf(bodyOf(input.copy(task = now.text)))
    val mark  = PromptMark(
      exchange("x4", 15L, ""),
      after,
      Some((exchange("x2", 8L, ""), before)),
      None,
      Some(PromptRecord(9L, Vector(now))),
      Some(PromptRecord(5L, Vector(recorded)))
    )
    assertEquals(mark.changedParts("task"), Some(Vector("shell", "shell / line")))
    val html = PromptView.html(SessionId("fake-session-1"), mark)
    assert(html.contains("""<p class="note">The parts that changed: shell, shell / line.</p>"""), html)
    // With no record of the earlier call, the tab names no part.
    assertEquals(mark.copy(recordBefore = None).changedParts("task"), None)
  }

  test("Prompt L36: the store finds the last record at or before a call, and the page shows it and its line") {
    withRoot { root =>
      val session = SessionId("fake-session-1")
      // The record comes after the StepStarted of the first step, at seq 4.
      val entries = InspectorLaws.turn.patch(4, Vector(Entry.PromptRecorded(Vector(recorded))), 0)
      InspectorLaws.journal(root, session, entries): Unit
      val store = Store(root)
      assertEquals(store.record(session, 3L), None)
      assertEquals(store.record(session, 4L), Some(PromptRecord(4L, Vector(recorded))))
      assertEquals(store.record(session, 20L).map(_.seq), Some(4L))
      Files.createDirectories(SessionFile.folderOf(root))
      Files.writeString(
        ExchangeFile.pathOf(root, session),
        exchange("x1", 4L, bodyOf(input)).request.print + "\n",
        UTF_8
      )
      val inspector = Inspector.start(root, 0).fold(e => fail(e), identity)
      try
        val client = HttpClient.newHttpClient()
        val page   = client.send(
          HttpRequest.newBuilder(URI.create(inspector.url + s"s/${session.value}")).GET().build(),
          BodyHandlers.ofString()
        ).body()
        assert(page.contains("""<code>shell / line</code>"""), page)
        assert(page.contains("The task of the request is the text of the record #4"), page)
        // The Entries view has a line for the record, and the trajectory has no row for it.
        assert(page.contains("task · 3 parts · 26 characters"), page)
        assert(!page.contains("NOTE</span><div class=\"sum\">PromptRecorded"), page)
      finally inspector.close()
    }
  }

  // ── The page ──

  test("Prompt L24: the page puts the prompt before the first turn, with the Activated of the call in its settings") {
    withRoot { root =>
      val session = SessionId("fake-session-1")
      InspectorLaws.journal(root, session, InspectorLaws.turn): Unit
      Files.createDirectories(SessionFile.folderOf(root))
      // The second call has the same prompt, with another memory.
      val lines = Vector(
        exchange("x1", 3L, bodyOf(input)),
        exchange("x2", 8L, bodyOf(input.copy(memory = "FAKE-STEP-2")))
      ).map(_.request.print + "\n")
      Files.writeString(ExchangeFile.pathOf(root, session), lines.mkString, UTF_8)
      val store = Store(root)
      assertEquals(store.activation(session, 3L).map(_.seq), Some(0L))
      assertEquals(store.activation(session, -1L), None)
      val inspector = Inspector.start(root, 0).fold(e => fail(e), identity)
      try
        val client            = HttpClient.newHttpClient()
        def get(path: String) =
          client.send(HttpRequest.newBuilder(URI.create(inspector.url + path)).GET().build(), BodyHandlers.ofString())
            .body()
        val page = get(s"s/${session.value}")
        // The prompt comes after the note of `Activated` and before the turn, with the key of the turn.
        val note   = page.indexOf("""<section class="item other" data-key="0">""")
        val prompt = page.indexOf("""<section class="item prompt" data-key="1" data-prompt="x1">""")
        val turn   = page.indexOf("""<section class="item turn" data-key="1" """)
        assert(note >= 0 && note < prompt && prompt < turn, page)
        assert(page.contains("The activation: #0"), page)
        assert(!page.contains("data-prompt=\"x2\""), page)
        // The follow gets the same item. After the first call, the follow compares with the call before.
        assert(get(s"s/${session.value}/story?from=1&skipped=0").contains("data-prompt=\"x1\""))
        assert(!get(s"s/${session.value}/story?from=4&skipped=0").contains("data-prompt="))
        // A page that shows the entries from 4 on starts with the prompt of its first call.
        assert(get(s"s/${session.value}/story?from=4&skipped=4").contains("data-prompt=\"x2\""))
      finally inspector.close()
    }
  }
