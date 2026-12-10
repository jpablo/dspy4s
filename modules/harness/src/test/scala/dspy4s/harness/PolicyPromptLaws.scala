package dspy4s.harness

import dspy4s.core.contracts.{ConfigurationError, DynamicValues, History, RuntimeContext}
import dspy4s.core.data.Example
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.lm.contracts.{LmRequest, MessageRole}
import dspy4s.programs.optimization.OptimizableLeaf
import dspy4s.programs.strategies.Predict
import zio.blocks.schema.json.Json

import Models.*

/** The laws of the request of a call to the policy (CODE_HARNESS_DESIGN.md, 10.6): what each message holds. A measured
  * request (2026-11-12) gave the rules: the fields had no description, and the large fields came after the history, so
  * the endpoint could reuse only 256 tokens of its cache at each later step.
  */
/** The policy input before round 5 (2026-11-29), with no change: its task and its API reference are texts. The
  * reference of H1 for the API reference (docs/signatures/PROMPT_FORMS.md, 7.8, step 3).
  */
final case class InputBefore(
    task        : String,
    apiReference: String,
    memory      : String,
    status      : String,
    observation : String,
    history     : History
)

class PolicyPromptLaws extends munit.FunSuite:

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  private val input = PolicyInput(
    "FAKE-TASK",
    ApiText("FAKE-API", Vector.empty),
    "FAKE-MEMORY",
    "FAKE-STATUS",
    "FAKE-OBSERVATION",
    History.empty
  )

  /** The fixed fields of the session of `input`, in the marker form. */
  private val session = "[[ ## task ## ]]\nFAKE-TASK\n\n[[ ## apiReference ## ]]\nFAKE-API"

  /** The memory of `input`, in the marker form. */
  private val memory = "[[ ## memory ## ]]\nFAKE-MEMORY"

  /** The request of one call to the policy of the harness with `input`, through the adapter of a call to the policy. */
  private def requestOf(input: PolicyInput[String]): LmRequest =
    val model = ScriptLm(policy("FAKE-DONE", None))
    withModel(model) {
      val leaf = Predict(Harness.policySignature[String](Harness.policyInstructions), name = Some("policy"))
      leaf(input)(using PolicyAdapter.around(summon[RuntimeContext])).fold(e => fail(e.message), identity): Unit
    }
    model.requests.headOption.getOrElse(fail("no request"))

  private def system(request: LmRequest): String =
    request.messages.find(_.role == MessageRole.System).flatMap(_.text).getOrElse(fail("no system message"))

  // ── The fields ──

  test("Prompt: each field of the policy has a description, and the system message names it") {
    val signature = Harness.policySignature[String](Harness.policyInstructions)
    val fields    = signature.layout.inputFields ++ signature.layout.outputFields
    assertEquals(fields.map(_.name).toSet, Harness.policyFields.keySet)
    val text = system(requestOf(input.copy(userRequest = "FAKE-REQUEST")))
    fields.foreach { field =>
      val description = Harness.policyFields(field.name)
      assert(description.nonEmpty && text.contains(s"`${field.name}` (") && text.contains(description), field.name)
    }
  }

  // ── The order of the messages ──

  test("Prompt: policy input saved before the userRequest field still decodes") {
    val shape = Harness.policySignature[String](Harness.policyInstructions).inputShape
    val saved = DynamicValues.recordFilterKeys(shape.encode(input), _ != "userRequest")
    assertEquals(shape.decode(saved), Right(input))
  }

  test("Prompt: the active request is a field of the latest user message alongside the cell evidence") {
    val step = DynamicValues.record(
      "observation" -> DynamicValues.string("Earlier SDK mock"),
      "text"        -> DynamicValues.string("Check the server."),
      "code"        -> DynamicValues.record("text" -> DynamicValues.string("println(1)"))
    )
    val question = "Which format can I send to the export API?"
    val result   = requestOf(input.copy(
      userRequest = question,
      observation = "Server accepts table-v2",
      history = History(Vector(step))
    ))
    val last = result.messages.last
    assertEquals(last.role, MessageRole.User)
    assert(last.text.exists(_.startsWith(s"[[ ## userRequest ## ]]\n$question\n\n[[ ## status ## ]]")), last.toString)
    assert(last.text.exists(_.contains("[[ ## observation ## ]]\nServer accepts table-v2")), last.toString)
    assert(!system(result).contains(question))
    assert(!last.text.exists(_.contains("Earlier SDK mock")))
    assert(!system(requestOf(input)).contains("userRequest"))
  }

  test("Prompt: the system message ends with task and apiReference, and the one user message starts with the memory") {
    // So the endpoint can reuse the start of the request from its cache at each step (2026-11-12: 256 tokens of 3,245).
    // The memory changes at each turn, so it is not in the system message (PROMPT_PARTS.md, 4.4, 2026-12-09).
    val request = requestOf(input)
    assert(system(request).endsWith(session), system(request))
    assertEquals(request.messages.last.role, MessageRole.User)
    val last = request.messages.last.text.getOrElse("")
    assert(
      last.startsWith(s"$memory\n\n[[ ## status ## ]]\nFAKE-STATUS\n\n[[ ## observation ## ]]\nFAKE-OBSERVATION"),
      last
    )
    val all = request.messages.flatMap(_.text).mkString("\n")
    Vector("FAKE-TASK", "FAKE-API", "FAKE-MEMORY").foreach(value =>
      assertEquals(all.split(value, -1).length - 1, 1, value)
    )
  }

  test("Prompt: the steps of the turn come between the system message and the last message") {
    val step = dspy4s.core.contracts.DynamicValues.record(
      "observation" -> dspy4s.core.contracts.DynamicValues.string("FAKE-EARLIER"),
      "reasoning"   -> dspy4s.core.contracts.DynamicValues.string(""),
      "text"        -> dspy4s.core.contracts.DynamicValues.string("FAKE-STEP"),
      "code"        -> dspy4s.core.contracts.DynamicValues.record(
        "text" -> dspy4s.core.contracts.DynamicValues.string("println(1)")
      )
    )
    val request = requestOf(input.copy(history = History(Vector(step))))
    assertEquals(
      request.messages.map(_.role),
      Vector(MessageRole.System, MessageRole.User, MessageRole.Assistant, MessageRole.User)
    )
    assert(request.messages(1).text.exists(_.startsWith(s"$memory\n\n")), request.messages.toString)
    assert(request.messages(1).text.exists(_.contains("FAKE-EARLIER")), request.messages.toString)
    assert(request.messages(2).text.exists(_.contains("FAKE-STEP")), request.messages.toString)
    assert(system(request).endsWith(session), system(request))
    assert(!request.messages.last.text.exists(_.contains("FAKE-MEMORY")), request.messages.last.toString)
  }

  test("Prompt: an empty memory comes in no message") {
    val request = requestOf(input.copy(memory = ""))
    assert(system(request).endsWith(session), system(request))
    assert(!request.messages.last.text.exists(_.contains("[[ ## memory ## ]]")), request.messages.last.toString)
  }

  test("Prompt: a memory with white space at its end still goes to the start of the first user message") {
    // Live sessions of 2026-11-15 and 2026-11-16 (8b418720 and the controller): a memory line that was cut after a
    // space kept each fixed field of the turn in the last message, so the endpoint reused no start from its cache.
    Vector("FAKE-MEMORY ", "FAKE-MEMORY   ", "FAKE-MEMORY\n", "FAKE-MEMORY \t\n ").foreach { spaced =>
      val request = requestOf(input.copy(memory = spaced))
      assert(system(request).endsWith(session), s"${spaced.length}: ${system(request).takeRight(200)}")
      val last = request.messages.last.text.getOrElse("")
      assert(last.startsWith(s"$memory\n\n[[ ## status ## ]]\nFAKE-STATUS"), s"${spaced.length}: ${last.take(200)}")
    }
  }

  test("Prompt: with an empty memory, the last message starts with the status, with no blank line before it") {
    // The first request of each session of 2026-11-22 started its last message with a line end.
    val last = requestOf(input.copy(memory = "")).messages.last.text.getOrElse("")
    assert(last.startsWith("[[ ## status ## ]]\nFAKE-STATUS"), last.take(200))
  }

  // The live session de4b77a3 of 2026-12-03: the JSON fallback call lost the code of a step. A policy reply that does
  // not parse is the result of its step, so the policy has no fallback (CODE_HARNESS_DESIGN.md, 9).
  test("Prompt: the adapter of the policy has no fallback, and the adapter of each other leaf keeps its fallback") {
    val chat = dspy4s.adapters.ChatAdapter()
    assert(chat.fallback.nonEmpty, "the chat adapter has no JSON fallback")
    assertEquals(PolicyAdapter(chat).fallback, None)
    assertEquals(MarkerAdapter(chat).fallback, chat.fallback.map(MarkerAdapter(_)))
    // The policy and the other leaves get their adapters from the context of a call.
    val context                      = RuntimeContext(adapter = Some(chat))
    def adapterOf(c: RuntimeContext) = dspy4s.programs.runtime.SettingsProgramRuntime.adapterOrChat(c)
    assertEquals(adapterOf(PolicyAdapter.around(context)).fallback, None)
    assertEquals(adapterOf(MarkerAdapter.leafContext(context)).fallback, chat.fallback.map(MarkerAdapter(_)))
  }

  test("Prompt: a policy leaf with a demo fails before its request, with an error that names the demos") {
    // The review of 2026-12-09 (finding 14): the chat adapter puts the demos before the request, and withFixed puts the
    // memory at the start of the first user message. So with a demo, the memory went into the first demo.
    val demo = Example(
      values = DynamicValues.record(
        "status"      -> DynamicValues.string("FAKE-DEMO-STATUS"),
        "observation" -> DynamicValues.string("FAKE-DEMO-OBSERVATION"),
        "text"        -> DynamicValues.string("FAKE-DEMO-TEXT")
      ),
      inputKeys = Set("status", "observation")
    )
    val model  = ScriptLm(policy("FAKE-DONE", None))
    val result = withModel(model) {
      val signature = Harness.policySignature[String](Harness.policyInstructions)
      val leaf      = Predict(signature, demos = Vector(demo), name = Some("policy"))
      leaf(input)(using PolicyAdapter.around(summon[RuntimeContext]))
    }
    val first = model.requests.headOption.flatMap(_.messages.find(_.role == MessageRole.User)).flatMap(_.text)
    result match
      case Left(ConfigurationError(message)) => assert(message.contains("demo"), message)
      case other                             =>
        fail(s"the policy took a demo: $other. The first user message: ${first.getOrElse("none").take(300)}")
    assertEquals(model.requests.size, 0)
  }

  test("Prompt: withFixed leaves a prompt as it is for no fixed field, and puts each part only where its message is") {
    import dspy4s.adapters.contracts.FormattedPrompt
    import dspy4s.lm.contracts.Message
    val prompt = FormattedPrompt(
      Vector(Message(MessageRole.System, Some("FAKE-SYSTEM")), Message(MessageRole.User, Some("FAKE-USER")))
    )
    val task = "[[ ## task ## ]]\nFAKE-TASK"
    assertEquals(PolicyAdapter.withFixed(prompt, "", ""), prompt)
    val both = PolicyAdapter.withFixed(prompt, task, memory).messages.map(_.text)
    assertEquals(
      both,
      Vector(Some(s"FAKE-SYSTEM\n\n${PolicyAdapter.FixedHeader}\n\n$task"), Some(s"$memory\n\nFAKE-USER"))
    )
    // With no system message, the fields of the session have no place. With no user message, the memory has none.
    val noSystem = prompt.copy(messages = prompt.messages.drop(1))
    assertEquals(PolicyAdapter.withFixed(noSystem, task, ""), noSystem)
    assertEquals(
      PolicyAdapter.withFixed(noSystem, task, memory).messages.map(_.text),
      Vector(Some(s"$memory\n\nFAKE-USER"))
    )
    val noUser = prompt.copy(messages = prompt.messages.take(1))
    assertEquals(PolicyAdapter.withFixed(noUser, "", memory), noUser)
    // A user message with no text gets the memory as its text.
    val noText = prompt.copy(messages = prompt.messages.updated(1, Message(MessageRole.User)))
    assertEquals(PolicyAdapter.withFixed(noText, "", memory).messages(1).text, Some(memory))
  }

  // ── P6 and P7 (docs/code-harness/PROMPT_PARTS.md, 4.4) ──

  /** The roles and the texts of the request of one call to the policy with `input`, through `PolicyAdapter`. */
  private def messagesOf(input: PolicyInput[String]): Vector[(MessageRole, Option[String])] =
    requestOf(input).messages.map(m => m.role -> m.text)

  /** Each combination of fixed fields with white space, empty fields, and a history of zero or one step. */
  private def inputs: Vector[PolicyInput[String]] =
    val step = dspy4s.core.contracts.DynamicValues.record(
      "observation" -> dspy4s.core.contracts.DynamicValues.string("FAKE-EARLIER"),
      "reasoning"   -> dspy4s.core.contracts.DynamicValues.string(""),
      "text"        -> dspy4s.core.contracts.DynamicValues.string("FAKE-STEP"),
      "code"        -> dspy4s.core.contracts.DynamicValues.record(
        "text" -> dspy4s.core.contracts.DynamicValues.string("println(1)")
      )
    )
    for
      task    <- Vector("", "FAKE-TASK", "FAKE TASK\n\nline two  ")
      api     <- Vector("", "FAKE-API").map(ApiText(_, Vector.empty))
      memory  <- Vector("", "FAKE-MEMORY", "FAKE-MEMORY  ", "FAKE-MEMORY\n\n", " ")
      history <- Vector(History.empty, History(Vector(step)))
      request <- Vector("", "FAKE-REQUEST")
    yield PolicyInput(task, api, memory, request, "FAKE-STATUS", "FAKE-OBSERVATION", history)

  test(
    "Prompt P6: each request has the fields of the session at the end of the system message, the memory at the " +
      "start of the first user message, and each fixed field only there"
  ) {
    val markers = PolicyAdapter.Fixed.map(name => s"[[ ## $name ## ]]")
    inputs.foreach { in =>
      val messages = messagesOf(in)
      val system   = messages.collectFirst { case (MessageRole.System, Some(text)) => text }.getOrElse(fail("no system"))
      val api      = ApiText.render.render(in.apiReference).layout
      val shown    = Vector("task" -> in.task, "apiReference" -> api).filter(_._2.nonEmpty)
      if shown.isEmpty then assert(!system.contains(PolicyAdapter.FixedHeader), system)
      else
        val tail = system.substring(system.indexOf(PolicyAdapter.FixedHeader))
        shown.foreach((name, _) => assert(tail.contains(s"[[ ## $name ## ]]"), s"$name: $tail"))
        assert(!tail.contains("[[ ## memory ## ]]"), tail)
      val first = messages.indexWhere(_._1 == MessageRole.User)
      val user  = messages(first)._2.getOrElse("")
      assertEquals(user.startsWith("[[ ## memory ## ]]\n"), in.memory.nonEmpty, user)
      // No other message has the marker of a fixed field, and the first user message has only the memory.
      messages.indices.filter(_ > 0).foreach { i =>
        val text = messages(i)._2.getOrElse("")
        val rest = if i == first && in.memory.nonEmpty then text.drop("[[ ## memory ## ]]".length) else text
        markers.foreach(m => assert(!rest.contains(m), s"$m in $text"))
      }
      val status = "[[ ## status ## ]]\nFAKE-STATUS"
      assert(messages.last._2.exists(t => t.startsWith(status) || t.contains(s"\n\n$status")), messages.last.toString)
    }
  }

  test("Prompt P7: the memory changes only the start of the first user message, and never the system message") {
    // An endpoint that reuses only a system message that it saw before then reuses it at the first step of each turn
    // too (2026-12-09: 144 of 144 requests with a new system message had no cached token).
    inputs.filter(_.memory.nonEmpty).foreach { in =>
      val messages = messagesOf(in)
      val none     = messagesOf(in.copy(memory = ""))
      val first    = none.indexWhere(_._1 == MessageRole.User)
      assertEquals(messages.size, none.size, in.toString)
      messages.indices.filter(_ != first).foreach(i => assertEquals(messages(i), none(i), s"$i: $in"))
      val text  = messages(first)._2.getOrElse("")
      val after = none(first)._2.getOrElse("")
      assert(text.endsWith(s"\n\n$after"), s"$text\n---\n$after")
      val head = text.dropRight(after.length + 2)
      // The marker form has no white space at its two ends, so a memory of white space is the marker alone.
      assertEquals(head, s"[[ ## memory ## ]]\n${in.memory.strip}".strip, in.toString)
    }
  }

  // ── Round 5: the program task on the boundary (docs/signatures/PROMPT_FORMS.md, 7.8) ──

  /** The task text of a program call before round 5 (2026-11-29), with no change: the reference of H1. */
  private def taskBefore(head: String, fields: Vector[(String, Json)], preamble: Option[String]): String =
    val inputs =
      if fields.isEmpty then "The task has no input fields."
      else
        "The input fields, each also a val of the preamble:\n" +
          fields.map((name, value) => s"- $name: ${Window.cut(value.print, 2_000)}").mkString("\n")
    val source = preamble.fold("")(p => s"\n\nThe preamble of the REPL defines these names:\n```scala\n${p.trim}\n```")
    s"$head\n\n$inputs$source\n\nGive the result with submit."

  /** Each combination of a head, the input fields (none, one, and two with a long value that the task cuts) and a
    * preamble (none, empty, and with white space at its two ends).
    */
  private def programTasks: Vector[(String, Vector[(String, Json)], Option[String])] =
    for
      head   <- Vector("", "Do the task.", "FAKE HEAD\n\nline two  ", " ")
      fields <- Vector(
                  Vector.empty,
                  Vector("question" -> Json.String("FAKE-Q")),
                  Vector("a"        -> Json.String("x" * 2_100), "b" -> Json.Boolean(true))
                )
      preamble <- Vector(None, Some(""), Some("  val question: String = ???  "))
    yield (head, fields, preamble)

  /** The request of one call of `leaf` with `input`, through the adapter of a call to the policy. */
  private def requestWith[T](leaf: Predict[PolicyInput[T], PolicyStep], input: PolicyInput[T]): LmRequest =
    val model = ScriptLm(policy("FAKE-DONE", None))
    withModel(model) {
      leaf(input)(using PolicyAdapter.around(summon[RuntimeContext])).fold(e => fail(e.message), identity): Unit
    }
    model.requests.headOption.getOrElse(fail("no request"))

  test("H1 the text of a program task is the text of the builder before round 5, but for an empty head") {
    programTasks.foreach { (head, fields, preamble) =>
      val text   = ProgramTask.render.render(SessionTree.programTask(head, fields, preamble)).layout
      val before = taskBefore(head, fields, preamble)
      // An empty head leaves no part of the Doc, so its two blank lines go (PROMPT_FORMS.md, 7.8).
      assertEquals(text, if head.isEmpty then before.stripPrefix("\n\n") else before, s"$head $fields $preamble")
    }
  }

  test("H1 a program task gives the bytes of the request of a String task with its text") {
    val typed = Predict(Harness.policySignature[ProgramTask](Harness.policyInstructions), name = Some("policy"))
    val plain = Predict(Harness.policySignature[String](Harness.policyInstructions), name = Some("policy"))
    programTasks.foreach { (head, fields, preamble) =>
      val task = SessionTree.programTask(head, fields, preamble)
      val text = ProgramTask.render.render(task).layout
      assertEquals(requestWith(typed, input.copy(task = task)), requestWith(plain, input.copy(task = text)), head)
    }
  }

  test("H3 the policy input of a program task has a round trip, and the trace holds the structure of the task") {
    val signature = Harness.policySignature[ProgramTask](Harness.policyInstructions)
    programTasks.foreach { (head, fields, preamble) =>
      val typed = input.copy(task = SessionTree.programTask(head, fields, preamble))
      assertEquals(signature.inputShape.decode(signature.inputShape.encode(typed)), Right(typed))
    }
    val task  = SessionTree.programTask("Do the task.", Vector("question" -> Json.String("FAKE-Q")), None)
    val trace = withModel(ScriptLm(policy("FAKE-DONE", None))) {
      Predict(signature, name = Some("policy"))(input.copy(task = task))(using
        PolicyAdapter.around(summon[RuntimeContext])
      ).fold(e => fail(e.message), identity): Unit
      RuntimeEnvironment.current.trace
    }
    val held = trace.lastOption.flatMap(entry => DynamicValues.recordGet(entry.inputs, "task"))
    assertEquals(held, DynamicValues.recordGet(signature.inputShape.encode(input.copy(task = task)), "task"))
    val structural = held.exists {
      case _: zio.blocks.schema.DynamicValue.Record => true
      case _                                        => false
    }
    assert(structural, held.toString)
  }

  test("H4 an optimizer changes the instructions of the policy, and the view of its signature stays") {
    val leaf     = Predict(Harness.policySignature[ProgramTask](Harness.policyInstructions), name = Some("policy"))
    val optimize = summon[OptimizableLeaf[Predict[PolicyInput[ProgramTask], PolicyStep]]]
    val changed  = optimize.set(leaf, optimize.get(leaf).copy(instructions = Some("FAKE-NEW")))
    assertEquals(changed.signature.instructions, Some("FAKE-NEW"))
    assertEquals(changed.signature.view, leaf.signature.view)
    assertEquals(leaf.signature.view.forms.keySet, Set("task", "apiReference", "code"))
  }

  test("ProgramTask: the outline names the head, each input field, the preamble and the line about submit") {
    val task =
      SessionTree.programTask("FAKE-HEAD", Vector("question" -> Json.String("FAKE-Q")), Some("val question = 1"))
    val doc = ProgramTask.render.render(task)
    assertEquals(
      doc.outline.map(_.path),
      Vector(Vector("head"), Vector("inputs"), Vector("inputs", "question"), Vector("preamble"), Vector("submit"))
    )
    doc.outline.foreach(span => assert(span.start < span.end && span.end <= doc.layout.length, span.toString))
    val question = doc.outline.find(_.path == Vector("inputs", "question")).getOrElse(fail("no span of question"))
    assertEquals(doc.layout.substring(question.start, question.end), "- question: \"FAKE-Q\"")
  }

  test("programPolicy: the leaf of a program call keeps the instructions and the settings of the other leaf") {
    val other = Predict(
      Harness.policySignature[String]("FAKE-INSTRUCTIONS"),
      name = Some("policy"),
      config = DynamicValues.record("temperature" -> DynamicValues.string("0.5"))
    )
    val leaf = Harness.programPolicy(other)
    assertEquals(leaf.signature.instructions, Some("FAKE-INSTRUCTIONS"))
    assertEquals(
      (leaf.name, leaf.config, leaf.lm, leaf.tools, leaf.decisions),
      (other.name, other.config, other.lm, other.tools, other.decisions)
    )
    assertEquals(leaf.signature.view.forms.keySet, Set("task", "apiReference", "code"))
    assertEquals(
      leaf.signature.layout.inputFields.map(_.description),
      other.signature.layout.inputFields.map(_.description)
    )
  }

  // ── Round 5, step 3: the API reference on the boundary (docs/signatures/PROMPT_FORMS.md, 7.8) ──

  private def levels = dspy4s.harness.guest.Access.values.toVector

  /** Each mode: seven capabilities with three levels. */
  private def modes: Vector[dspy4s.harness.guest.Mode] =
    for
      files    <- levels
      shell    <- levels
      network  <- levels
      llm      <- levels
      sessions <- levels
      children <- levels
      store    <- levels
    yield dspy4s.harness.guest.Mode(files, shell, network, llm, sessions, children, store)

  test("H1 the text of the typed API reference is the header and the text of the filter, for each mode") {
    // ApiReferenceLaws checks that the text of the filter is the text before round 5 for each mode.
    modes.foreach(mode =>
      assertEquals(
        ApiText.render.render(ApiText.of(mode)).layout,
        s"${ApiText.Header}\n\n${dspy4s.harness.repl.ApiReference(mode)}",
        mode.toString
      )
    )
    assertEquals(modes.size, 2_187)
  }

  test("H1 a typed API reference gives the bytes of the request of the policy input before round 5") {
    val typed  = Predict(Harness.policySignature[String](Harness.policyInstructions), name = Some("policy"))
    val before = Predict(
      Harness.withPolicyFields(dspy4s.signatures.Signature.derived[InputBefore, PolicyStep](
        "policy",
        Harness.policyInstructions
      )),
      name = Some("policy")
    )
    val shown = dspy4s.harness.guest.Mode
    Vector(shown.full, shown.local, shown.readOnly, shown.controller, shown.closed, HarnessEnv.taskMode).foreach {
      mode =>
        val api   = ApiText.of(mode)
        val now   = requestWith(typed, input.copy(apiReference = api))
        val model = ScriptLm(policy("FAKE-DONE", None))
        withModel(model) {
          before(InputBefore(
            "FAKE-TASK",
            Harness.apiReference(mode),
            "FAKE-MEMORY",
            "FAKE-STATUS",
            "FAKE-OBSERVATION",
            History.empty
          ))(using
            PolicyAdapter.around(summon[RuntimeContext])
          ).fold(e => fail(e.message), identity): Unit
        }
        assertEquals(now, model.requests.headOption.getOrElse(fail("no request")), mode.toString)
    }
  }

  test("ApiText: the outline has a label for each file and each call, and each span covers the text of its call") {
    val doc   = ApiText.render.render(ApiText.of(dspy4s.harness.guest.Mode.full))
    val paths = doc.outline.map(_.path)
    assert(paths.contains(Vector("Guest.scala")) && paths.contains(Vector("SessionTypes.scala")), paths.toString)
    val calls = doc.outline.filter(span => span.path.size == 3 && span.path.take(2) == Vector("Guest.scala", "api"))
    assert(calls.size >= 20, calls.map(_.path).toString)
    calls.foreach { span =>
      val text = doc.layout.substring(span.start, span.end)
      val name = span.path.last
      assert(raw"\bdef\s+$name\b".r.findFirstIn(text).isDefined, s"$name: $text")
      assert(!text.startsWith("\n") && !text.endsWith("\n"), s"$name: $text")
    }
  }
