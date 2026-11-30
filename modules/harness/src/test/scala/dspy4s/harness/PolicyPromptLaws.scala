package dspy4s.harness

import dspy4s.core.contracts.{History, RuntimeContext}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.lm.contracts.{LmRequest, MessageRole}
import dspy4s.programs.strategies.Predict

import Models.*

/** The laws of the request of a call to the policy (CODE_HARNESS_DESIGN.md, 10.6): what each message holds. A measured
  * request (2026-11-12) gave the rules: the fields had no description, and the large fields came after the history, so
  * the endpoint could reuse only 256 tokens of its cache at each later step.
  */
class PolicyPromptLaws extends munit.FunSuite:

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  private val input =
    PolicyInput("FAKE-TASK", "FAKE-API", "FAKE-MEMORY", "FAKE-STATUS", "FAKE-OBSERVATION", History.empty)

  /** The fixed fields of `input`, in the marker form. */
  private val fixed =
    "[[ ## task ## ]]\nFAKE-TASK\n\n[[ ## apiReference ## ]]\nFAKE-API\n\n[[ ## memory ## ]]\nFAKE-MEMORY"

  /** The request of one call to the policy of the harness with `input`, through the adapter of a call to the policy. */
  private def requestOf(input: PolicyInput): LmRequest =
    val model = ScriptLm(policy("FAKE-DONE", None))
    withModel(model) {
      val leaf = Predict(Harness.policySignature(Harness.policyInstructions), name = Some("policy"))
      leaf(input)(using PolicyAdapter.around(summon[RuntimeContext])).fold(e => fail(e.message), identity): Unit
    }
    model.requests.headOption.getOrElse(fail("no request"))

  private def system(request: LmRequest): String =
    request.messages.find(_.role == MessageRole.System).flatMap(_.text).getOrElse(fail("no system message"))

  // ── The fields ──

  test("Prompt: each field of the policy has a description, and the system message names it") {
    val signature = Harness.policySignature(Harness.policyInstructions)
    val fields    = signature.layout.inputFields ++ signature.layout.outputFields
    assertEquals(fields.map(_.name).toSet, Harness.policyFields.keySet)
    val text = system(requestOf(input))
    fields.foreach { field =>
      val description = Harness.policyFields(field.name)
      assert(description.nonEmpty && text.contains(s"`${field.name}` (") && text.contains(description), field.name)
    }
  }

  // ── The order of the messages ──

  test("Prompt: the system message ends with task, apiReference and memory, and the last message has the rest") {
    // So the endpoint can reuse the start of the request from its cache at each step (2026-11-12: 256 tokens of 3,245).
    val request = requestOf(input)
    assert(system(request).endsWith(fixed), system(request))
    assertEquals(request.messages.last.role, MessageRole.User)
    val last = request.messages.last.text.getOrElse("")
    assert(last.startsWith("[[ ## status ## ]]\nFAKE-STATUS\n\n[[ ## observation ## ]]\nFAKE-OBSERVATION"), last)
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
      "code"        -> dspy4s.core.contracts.DynamicValues.string("println(1)")
    )
    val request = requestOf(input.copy(history = History(Vector(step))))
    assertEquals(
      request.messages.map(_.role),
      Vector(MessageRole.System, MessageRole.User, MessageRole.Assistant, MessageRole.User)
    )
    assert(request.messages(1).text.exists(_.contains("FAKE-EARLIER")), request.messages.toString)
    assert(request.messages(2).text.exists(_.contains("FAKE-STEP")), request.messages.toString)
    assert(system(request).endsWith(fixed), system(request))
  }

  test("Prompt: an empty memory comes in no message") {
    val request = requestOf(input.copy(memory = ""))
    assert(
      system(request).endsWith("[[ ## task ## ]]\nFAKE-TASK\n\n[[ ## apiReference ## ]]\nFAKE-API"),
      system(request)
    )
    assert(!request.messages.last.text.exists(_.contains("[[ ## memory ## ]]")), request.messages.last.toString)
  }

  test("Prompt: a memory with white space at its end still goes to the system message") {
    // Live sessions of 2026-11-15 and 2026-11-16 (8b418720 and the controller): a memory line that was cut after a
    // space kept each fixed field of the turn in the last message, so the endpoint reused no start from its cache.
    Vector("FAKE-MEMORY ", "FAKE-MEMORY   ", "FAKE-MEMORY\n", "FAKE-MEMORY \t\n ").foreach { memory =>
      val request = requestOf(input.copy(memory = memory))
      assert(system(request).endsWith(fixed), s"${memory.length}: ${system(request).takeRight(200)}")
      val last = request.messages.last.text.getOrElse("")
      assert(last.startsWith("[[ ## status ## ]]\nFAKE-STATUS"), s"${memory.length}: ${last.take(200)}")
      assert(!last.contains("FAKE-MEMORY"), s"${memory.length}: ${last.take(200)}")
    }
  }

  test("Prompt: with an empty memory, the last message starts with the status, with no blank line before it") {
    // The first request of each session of 2026-11-22 started its last message with a line end.
    val last = requestOf(input.copy(memory = "")).messages.last.text.getOrElse("")
    assert(last.startsWith("[[ ## status ## ]]\nFAKE-STATUS"), last.take(200))
  }

  test("Prompt: withFixed leaves a prompt as it is for no fixed field and for no system message") {
    import dspy4s.adapters.contracts.FormattedPrompt
    import dspy4s.lm.contracts.Message
    val prompt = FormattedPrompt(
      Vector(Message(MessageRole.System, Some("FAKE-SYSTEM")), Message(MessageRole.User, Some("FAKE-USER")))
    )
    assertEquals(PolicyAdapter.withFixed(prompt, ""), prompt)
    val noSystem = prompt.copy(messages = prompt.messages.drop(1))
    assertEquals(PolicyAdapter.withFixed(noSystem, "[[ ## task ## ]]\nFAKE-TASK"), noSystem)
    assertEquals(
      PolicyAdapter.withFixed(prompt, "[[ ## task ## ]]\nFAKE-TASK").messages.head.text,
      Some(s"FAKE-SYSTEM\n\n${PolicyAdapter.FixedHeader}\n\n[[ ## task ## ]]\nFAKE-TASK")
    )
  }

  // ── P6 and P7 (docs/code-harness/PROMPT_PARTS.md, 4.4) ──

  /** The adapter of a policy call before 2026-11-29, with its rule `moved`, as the reference of P7. */
  private final case class OldPolicyAdapter(delegate: dspy4s.adapters.contracts.Adapter)
      extends dspy4s.adapters.contracts.DelegatingAdapter:
    override protected def wrap(next: dspy4s.adapters.contracts.Adapter): dspy4s.adapters.contracts.Adapter =
      OldPolicyAdapter(next)
    override def format(invocation: dspy4s.adapters.contracts.AdapterInvocation)(using RuntimeContext) =
      delegate.format(invocation).map { prompt =>
        val values                                                           = PolicyAdapter.Fixed.flatMap(name => invocation.inputs.get(name).map(name -> _))
        val shown                                                            = values.filterNot((_, v) => dspy4s.core.contracts.DynamicValues.asString(v).contains(""))
        def marked(fields: Vector[(String, zio.blocks.schema.DynamicValue)]) =
          if fields.isEmpty then ""
          else
            delegate.formatUserMessageContent(
              invocation.layout,
              dspy4s.core.contracts.DynamicValues.recordFromEntries(fields)
            )
        OldPolicyAdapter.moved(prompt, marked(values), marked(shown))
      }

  private object OldPolicyAdapter:
    def moved(
        prompt: dspy4s.adapters.contracts.FormattedPrompt,
        prefix: String,
        shown : String
    ): dspy4s.adapters.contracts.FormattedPrompt =
      val messages = prompt.messages
      val first    = messages.indexWhere(_.role == MessageRole.System)
      val last     = messages.lastIndexWhere(_.role == MessageRole.User)
      val changed  =
        for
          _      <- Option.when(prefix.nonEmpty && first >= 0 && first < last)(())
          text   <- messages(last).text.filter(_.startsWith(prefix))
          gap     = text.drop(prefix.length).takeWhile(dspy4s.core.contracts.PythonText.isSpace)
          rest   <- Option.when(gap.endsWith("\n\n"))(text.drop(prefix.length + gap.length))
          system <- messages(first).text
        yield
          val head = if shown.isEmpty then system else s"$system\n\n${PolicyAdapter.FixedHeader}\n\n$shown"
          messages
            .updated(first, messages(first).copy(text = Some(head)))
            .updated(last, messages(last).copy(text = Some(rest)))
      changed.fold(prompt)(updated => prompt.copy(messages = updated))

  /** The roles and the texts of the request of one call to the policy with `input`, through the adapter that `around`
    * gives for the adapter of the context.
    */
  private def messagesOf(
      input : PolicyInput,
      around: dspy4s.adapters.contracts.Adapter => dspy4s.adapters.contracts.Adapter
  )
      : Vector[(MessageRole, Option[String])] =
    val model = ScriptLm(policy("FAKE-DONE", None))
    withModel(model) {
      val context = summon[RuntimeContext]
      val adapter = around(dspy4s.programs.runtime.SettingsProgramRuntime.adapterOrChat(context))
      val leaf    = Predict(Harness.policySignature(Harness.policyInstructions), name = Some("policy"))
      leaf(input)(using context.withServices(context.services.copy(adapter = Some(adapter))))
        .fold(e => fail(e.message), identity): Unit
    }
    model.requests.headOption.getOrElse(fail("no request")).messages.map(m => m.role -> m.text)

  /** Each combination of fixed fields with white space, empty fields, and a history of zero or one step. */
  private def inputs: Vector[PolicyInput] =
    val step = dspy4s.core.contracts.DynamicValues.record(
      "observation" -> dspy4s.core.contracts.DynamicValues.string("FAKE-EARLIER"),
      "reasoning"   -> dspy4s.core.contracts.DynamicValues.string(""),
      "text"        -> dspy4s.core.contracts.DynamicValues.string("FAKE-STEP"),
      "code"        -> dspy4s.core.contracts.DynamicValues.string("println(1)")
    )
    for
      task    <- Vector("", "FAKE-TASK", "FAKE TASK\n\nline two  ")
      api     <- Vector("", "FAKE-API")
      memory  <- Vector("", "FAKE-MEMORY", "FAKE-MEMORY  ", "FAKE-MEMORY\n\n", " ")
      history <- Vector(History.empty, History(Vector(step)))
    yield PolicyInput(task, api, memory, "FAKE-STATUS", "FAKE-OBSERVATION", history)

  test(
    "Prompt P6: each request has the fixed fields that are not empty at the end of the system message, and only there"
  ) {
    val markers = PolicyAdapter.Fixed.map(name => s"[[ ## $name ## ]]")
    inputs.foreach { in =>
      val messages = messagesOf(in, PolicyAdapter(_))
      val system   = messages.collectFirst { case (MessageRole.System, Some(text)) => text }.getOrElse(fail("no system"))
      val shown    = Vector("task" -> in.task, "apiReference" -> in.apiReference, "memory" -> in.memory)
        .filter(_._2.nonEmpty)
      if shown.isEmpty then assert(!system.contains(PolicyAdapter.FixedHeader), system)
      else
        val tail = system.substring(system.indexOf(PolicyAdapter.FixedHeader))
        shown.foreach((name, _) => assert(tail.contains(s"[[ ## $name ## ]]"), s"$name: $tail"))
      // No other message has the marker of a fixed field.
      messages.drop(1).flatMap(_._2).foreach(text => markers.foreach(m => assert(!text.contains(m), s"$m in $text")))
      assert(messages.last._2.exists(_.startsWith("[[ ## status ## ]]\nFAKE-STATUS")), messages.last.toString)
    }
  }

  test("Prompt P7: where the rule before 2026-11-29 moved the fixed fields, the request is the same") {
    val matched = inputs.filter { in =>
      val old = messagesOf(in, OldPolicyAdapter(_))
      old != messagesOf(in, identity)
    }
    assert(matched.size >= inputs.size / 2, s"${matched.size} of ${inputs.size}")
    matched.foreach(in =>
      assertEquals(messagesOf(in, PolicyAdapter(_)), messagesOf(in, OldPolicyAdapter(_)), in.toString)
    )
  }
