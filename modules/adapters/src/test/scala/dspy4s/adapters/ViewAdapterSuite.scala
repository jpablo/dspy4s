package dspy4s.adapters

import dspy4s.adapters.contracts.{Adapter, AdapterInvocation, DelegatingAdapter, FormattedPrompt}
import dspy4s.core.contracts.{
  DspyError,
  DynamicValues,
  FieldSpec,
  History,
  ParseError,
  RuntimeContext,
  SignatureLayout,
  TypeRef,
  ValidationError
}
import dspy4s.core.data.Example
import dspy4s.core.prompt.{Code, FieldForm, InputType, OutputType, PromptView, Render}
import dspy4s.lm.contracts.{LmOutput, LmRequest, MessageRole}
import zio.blocks.schema.{DynamicValue, Schema}

/** The laws of `ViewAdapter` (docs/signatures/PROMPT_FORMS.md, 7.4 and 7.6): B1, B4, V6, V7 and V8, and the parse of a
  * formed output. A signature asks for a fix of some Scala code: the input `context` and the output `fix` are `Code`
  * values, and the record holds each one as the structure `{"text": ...}`.
  */
class ViewAdapterSuite extends munit.FunSuite:

  private given RuntimeContext = RuntimeContext()

  private type Scala = Code["scala"]

  private val scala: OutputType[Scala] = summon[OutputType[Scala]]

  private def encode(code: Scala): DynamicValue = DynamicValues.record("text" -> DynamicValues.string(code.text))

  private def decode(value: DynamicValue): Either[DspyError, Scala] =
    value match
      case record: DynamicValue.Record =>
        DynamicValues.recordGet(record, "text").flatMap(DynamicValues.asString).map(Code["scala"](_))
          .toRight(ValidationError("no text"))
      case _ => Left(ValidationError("not a record"))

  private val view = PromptView(Map(
    "context" -> FieldForm.input(scala)(decode),
    "fix"     -> FieldForm.output(scala)(decode, encode)
  ))

  private val layout: SignatureLayout = SignatureLayout.create(
    "fix",
    Vector(
      FieldSpec("question"),
      FieldSpec("context", TypeRef.json),
      FieldSpec("history", TypeRef.history)
    ),
    Vector(FieldSpec("explanation"), FieldSpec("fix", TypeRef.json)),
    Some("Fix the code.")
  ).fold(e => throw AssertionError(e.message), identity)

  private def code(text: String): DynamicValue = encode(Code["scala"](text))

  private val step = DynamicValues.recordFromEntries(Vector(
    "question"    -> DynamicValues.string("FAKE-Q1"),
    "context"     -> code("val h = 1"),
    "explanation" -> DynamicValues.string("FAKE-E1"),
    "fix"         -> code("val g = 1")
  ))

  private val demo = Example(values =
    DynamicValues.recordFromEntries(Vector(
      "question"    -> DynamicValues.string("FAKE-Q0"),
      "context"     -> code("val d = 0"),
      "explanation" -> DynamicValues.string("FAKE-E0"),
      "fix"         -> code("val e = 0")
    ))
  ).withInputs(Set("question", "context"))

  private val invocation = AdapterInvocation(
    layout = layout,
    demos = Vector(demo),
    inputs = Example(
      values = DynamicValues.recordFromEntries(Vector(
        "question" -> DynamicValues.string("FAKE-Q2"),
        "context"  -> code("val a = 1"),
        "history"  -> summon[Schema[History]].toDynamicValue(History(Vector(step)))
      )),
      inputKeys = Set("question", "context", "history")
    ),
    request = LmRequest(model = "fake-model")
  )

  private def texts(prompt: FormattedPrompt): Vector[(MessageRole, String)] =
    prompt.messages.map(m => m.role -> m.text.getOrElse(""))

  private def fenced(text: String): String = s"```scala\n$text\n```"

  // ── V6: one view for each place ──

  test("V6 a Code value shows as its fence in a demo, in the history and in the request, and never as its structure") {
    val prompt = ViewAdapter(view, ChatAdapter()).format(invocation).fold(e => fail(e.message), texts)
    val all    = prompt.map(_._2).mkString("\n")
    Vector("val d = 0", "val e = 0", "val h = 1", "val g = 1", "val a = 1").foreach(text =>
      assert(all.contains(fenced(text)), s"$text in $all")
    )
    assert(!all.contains("\"text\""), all)
    // The order of the messages: the system message, the demo, the step of the history, and the request.
    assertEquals(
      prompt.map(_._1),
      Vector(
        MessageRole.System,
        MessageRole.User,
        MessageRole.Assistant,
        MessageRole.User,
        MessageRole.Assistant,
        MessageRole.User
      )
    )
    assert(prompt(1)._2.contains(fenced("val d = 0")) && prompt(2)._2.contains(fenced("val e = 0")), prompt.toString)
    assert(prompt(3)._2.contains(fenced("val h = 1")) && prompt(4)._2.contains(fenced("val g = 1")), prompt.toString)
    assert(prompt(5)._2.contains(fenced("val a = 1")), prompt(5)._2)
  }

  // ── B4: the type in the field list, and the note of an output ──

  test(
    "B4 the field list names the type and its description, and the note and the reminder of an output are its note"
  ) {
    val prompt = ViewAdapter(view, ChatAdapter()).format(invocation).fold(e => fail(e.message), texts)
    val system = prompt.head._2
    assert(system.contains("`context` (Code): "), system)
    assert(system.contains("Type description of Code: Source code in scala."), system)
    assert(system.contains("`fix` (Code): "), system)
    assert(system.contains("# note: the value you produce must be the source code in one ```scala fence"), system)
    assert(prompt.last._2.contains("`[[ ## fix ## ]]` (must be the source code in one ```scala fence)"), prompt.last._2)
  }

  // ── The parse ──

  test("V2 the parse gives the structural value of a formed output, and leaves the other outputs as they are") {
    val reply  = "[[ ## explanation ## ]]\nFAKE-OK\n\n[[ ## fix ## ]]\n```scala\nval y = 2\n```\n\n[[ ## completed ## ]]"
    val parsed = ViewAdapter(view, ChatAdapter()).parse(invocation, LmOutput(text = reply))
      .fold(e => fail(e.message), _.values)
    assertEquals(DynamicValues.recordGet(parsed, "fix"), Some(code("val y = 2")))
    assertEquals(DynamicValues.recordGet(parsed, "explanation"), Some(DynamicValues.string("FAKE-OK")))
  }

  test("V7 a failed read is a ParseError with the raw reply, and the fallback has the same view") {
    val reply  = "[[ ## explanation ## ]]\nFAKE-OK\n\n[[ ## fix ## ]]\n```python\nx = 1\n```\n\n[[ ## completed ## ]]"
    val parsed = ViewAdapter(view, ChatAdapter()).parse(invocation, LmOutput(text = reply))
    parsed match
      case Left(ParseError(_, message, Some(raw))) =>
        assert(message.startsWith("The field fix: "), message)
        assertEquals(raw, reply)
      case other => fail(s"not a parse error with the raw reply: $other")
    val fallback = ViewAdapter(view, ChatAdapter()).fallback
    assertEquals(fallback.collect { case v: ViewAdapter => v.view }, Some(view))
  }

  // ── V8: the output schema ──

  /** An adapter that keeps the invocation of its last format. */
  private final class Kept(val delegate: Adapter) extends DelegatingAdapter:
    var seen: Option[AdapterInvocation]                                                                          = None
    override protected def wrap(next: Adapter): Adapter                                                          = Kept(next)
    override def format(invocation: AdapterInvocation)(using RuntimeContext): Either[DspyError, FormattedPrompt] =
      seen = Some(invocation)
      delegate.format(invocation)

  test("V8 the output schema of a formed output is a string schema, and the other outputs keep theirs") {
    val schema = DynamicValues.record(
      "type"       -> DynamicValues.string("object"),
      "properties" -> DynamicValues.record(
        "explanation" -> DynamicValues.record("type" -> DynamicValues.string("string")),
        "fix"         -> DynamicValues.record(
          "type"       -> DynamicValues.string("object"),
          "properties" -> DynamicValues.record("text" -> DynamicValues.record("type" -> DynamicValues.string("string")))
        )
      )
    )
    val kept = Kept(ChatAdapter())
    ViewAdapter(
      view,
      kept
    ).format(invocation.copy(outputJsonSchema = Some(schema))).fold(e => fail(e.message), identity): Unit
    val properties = kept.seen.flatMap(_.outputJsonSchema).flatMap(DynamicValues.recordGet(_, "properties"))
    val record     = properties.collect { case r: DynamicValue.Record => r }.getOrElse(fail(s"no properties: $kept"))
    assertEquals(
      DynamicValues.recordGet(record, "fix"),
      Some(DynamicValues.record("type" -> DynamicValues.string("string")))
    )
    assertEquals(
      DynamicValues.recordGet(record, "explanation"),
      Some(DynamicValues.record("type" -> DynamicValues.string("string")))
    )
    // The inputs that the delegate gets hold the text of the formed field.
    assertEquals(
      kept.seen.flatMap(_.inputs.get("context")),
      Some(DynamicValues.string(fenced("val a = 1")))
    )
  }

  // ── V10: a text input type ──

  test("V10 a field with a text form gives the request of a String field with the same text") {
    val prose                                           = InputType.text(Render.text.contramap[Scala](code => s"The code:\n${code.text}"))
    val view                                            = PromptView(Map("context" -> FieldForm.input(prose)(decode)))
    def layoutWith(context: FieldSpec): SignatureLayout =
      SignatureLayout.create(
        "fix",
        Vector(FieldSpec("question"), context),
        Vector(FieldSpec("explanation")),
        Some("Fix the code.")
      ).fold(e => throw AssertionError(e.message), identity)
    def invocationOf(layout: SignatureLayout, context: DynamicValue): AdapterInvocation =
      AdapterInvocation(
        layout = layout,
        demos = Vector.empty,
        inputs = Example(
          values =
            DynamicValues.recordFromEntries(Vector("question" -> DynamicValues.string("FAKE-Q"), "context" -> context)),
          inputKeys = Set("question", "context")
        ),
        request = LmRequest(model = "fake-model")
      )
    Vector("val a = 1", "", "line 1\nline 2").foreach { text =>
      val formed    = invocationOf(layoutWith(FieldSpec("context", TypeRef.json)), code(text))
      val reference = invocationOf(layoutWith(FieldSpec("context")), DynamicValues.string(s"The code:\n$text"))
      Vector(ChatAdapter(), JSONAdapter()).foreach { adapter =>
        val expected = adapter.format(reference).fold(e => fail(e.message), identity)
        assertEquals(ViewAdapter(view, adapter).format(formed), Right(expected), text)
      }
    }
  }

  // ── B1: the empty view ──

  test("B1 the empty view gives the prompt and the parse of the delegate") {
    val plain = ViewAdapter(PromptView.empty, ChatAdapter())
    assertEquals(plain.format(invocation), ChatAdapter().format(invocation))
    val reply =
      "[[ ## explanation ## ]]\nFAKE-OK\n\n[[ ## fix ## ]]\n{\"text\": \"val y = 2\"}\n\n[[ ## completed ## ]]"
    assertEquals(
      plain.parse(invocation, LmOutput(text = reply)),
      ChatAdapter().parse(invocation, LmOutput(text = reply))
    )
    assertEquals(
      plain.formatUserMessageContent(layout, invocation.inputs.values),
      ChatAdapter().formatUserMessageContent(layout, invocation.inputs.values)
    )
  }

  test("the user text of a turn shows the text of a formed field") {
    val text = ViewAdapter(view, ChatAdapter()).formatUserMessageContent(layout, step)
    assert(text.contains(s"[[ ## context ## ]]\n${fenced("val h = 1")}"), text)
  }
