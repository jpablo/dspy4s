package dspy4s.programs

import dspy4s.adapters.ChatAdapter
import dspy4s.core.contracts.{
  DspyError, DynamicValues, FieldSpec, RuntimeContext, SignatureLayout, TypeRef, ValidationError
}
import dspy4s.core.prompt.{Code, FieldForm, OutputType, PromptView}
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.lm.contracts.{LanguageModel, LmMode, LmOutput, LmRequest, LmResponse, MessageRole}
import dspy4s.programs.contracts.ProgramCall
import dspy4s.programs.runtime.{PredictEngine, SettingsProgramRuntime}
import zio.blocks.schema.DynamicValue

import scala.collection.mutable.ArrayBuffer

/** The install of a prompt view in `PredictEngine` (docs/signatures/PROMPT_FORMS.md, 7.4): the request shows the text
  * of each formed field, the prediction holds the structural value of each formed output, the output check sees that
  * value, and a failed read gets the fallback adapter with the same view (V7).
  */
class ViewEngineSuite extends munit.FunSuite:

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  private class Script(replies: String*) extends LanguageModel:
    override val id: String              = "scripted"
    override val mode: LmMode            = LmMode.Chat
    val requests: ArrayBuffer[LmRequest] = ArrayBuffer.empty

    override def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] =
      requests += request
      Right(LmResponse(outputs = Vector(LmOutput(text = replies(requests.size - 1)))))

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
    Vector(FieldSpec("question"), FieldSpec("context", TypeRef.json)),
    Vector(FieldSpec("explanation"), FieldSpec("fix", TypeRef.json))
  ).fold(e => throw AssertionError(e.message), identity)

  /** The check of the outputs, as `Predict` gives it: the value of `fix` must decode. */
  private val checks = ArrayBuffer.empty[DynamicValue.Record]

  private def engine(view: PromptView): PredictEngine =
    PredictEngine(
      layout = layout,
      demos = Vector.empty,
      moduleName = "fix",
      runtime = SettingsProgramRuntime.default,
      config = DynamicValue.Record.empty,
      lm = None,
      tools = Vector.empty,
      decisions = Map.empty,
      checkOutput = values =>
        checks += values
        DynamicValues.recordGet(values, "fix").toRight(ValidationError("no fix")).flatMap(decode).map(_ => ())
      ,
      view = view
    )

  private val input = DynamicValues.recordFromEntries(Vector(
    "question" -> DynamicValues.string("FAKE-QUESTION"),
    "context"  -> encode(Code["scala"]("val a = 1"))
  ))

  private def run(engine: PredictEngine, model: Script) =
    RuntimeEnvironment.withSettings(RuntimeContext(lm = Some(model), adapter = Some(ChatAdapter()))) {
      engine.execute(ProgramCall(input))(using RuntimeEnvironment.current)
    }

  private def lastUser(request: LmRequest): String =
    request.messages.filter(_.role == MessageRole.User).lastOption.flatMap(_.text).getOrElse("")

  test("View engine: a failed read of the chat reply gets the JSON fallback with the same view") {
    val chat  = "[[ ## explanation ## ]]\nFAKE-OK\n\n[[ ## fix ## ]]\n```python\nx = 1\n```\n\n[[ ## completed ## ]]"
    val json  = """{"explanation": "FAKE-OK", "fix": "```scala\nval z = 3\n```"}"""
    val model = Script(chat, json)
    checks.clear()
    val raw = run(engine(view), model).fold(e => fail(e.message), identity)
    assertEquals(model.requests.size, 2)
    model.requests.foreach(request => assert(lastUser(request).contains("```scala\nval a = 1\n```"), lastUser(request)))
    assertEquals(DynamicValues.recordGet(raw.values, "fix"), Some(encode(Code["scala"]("val z = 3"))))
    // The check of the outputs sees the structural value, never the text of the reply.
    assert(
      checks.nonEmpty && checks.forall(DynamicValues.recordGet(_, "fix").exists(decode(_).isRight)),
      checks.toString
    )
  }

  test("View engine: with the empty view, the request shows the structure of the record, as before") {
    val model =
      Script("[[ ## explanation ## ]]\nFAKE-OK\n\n[[ ## fix ## ]]\n{\"text\": \"val b = 2\"}\n\n[[ ## completed ## ]]")
    checks.clear()
    val raw = run(engine(PromptView.empty), model).fold(e => fail(e.message), identity)
    assert(lastUser(model.requests.head).contains("""{"text": "val a = 1"}"""), lastUser(model.requests.head))
    assertEquals(DynamicValues.recordGet(raw.values, "fix"), Some(encode(Code["scala"]("val b = 2"))))
  }
