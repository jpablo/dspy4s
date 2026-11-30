package dspy4s.programs

import dspy4s.adapters.ChatAdapter
import dspy4s.core.contracts.{DspyError, DynamicValues, RuntimeContext}
import dspy4s.core.data.Example
import dspy4s.core.prompt.Code
import dspy4s.core.runtime.RuntimeEnvironment
import dspy4s.lm.contracts.{LanguageModel, LmMode, LmOutput, LmRequest, LmResponse, MessageRole}
import dspy4s.programs.contracts.ProgramCall
import dspy4s.programs.strategies.{ChainOfThought, Predict, ReAct}
import dspy4s.signatures.Signature
import zio.blocks.schema.DynamicValue

import scala.collection.mutable.ArrayBuffer

final case class ViewAsk(question: String, context: Code["scala"])
final case class ViewAnswer(explanation: String, fix: Code["scala"])

/** The prompt view of a derived signature, end to end (docs/signatures/PROMPT_FORMS.md, 7.5 and 7.6): `Predict` and the
  * programs that compose a signature show each formed field with its form, and each value stays structural outside the
  * adapter (V4). The signature asks for a fix of some Scala code, and the forms come from the given of `Code`, which
  * the derivation finds.
  */
class SignatureViewSuite extends munit.FunSuite:

  override def beforeEach(context: BeforeEach): Unit = RuntimeEnvironment.resetForTests()
  override def afterEach(context : AfterEach): Unit  = RuntimeEnvironment.resetForTests()

  private class Script(replies: String*) extends LanguageModel:
    override val id: String              = "scripted"
    override val mode: LmMode            = LmMode.Chat
    val requests: ArrayBuffer[LmRequest] = ArrayBuffer.empty

    override def call(request: LmRequest)(using RuntimeContext): Either[DspyError, LmResponse] =
      requests += request
      Right(LmResponse(outputs = Vector(LmOutput(text = replies(requests.size - 1)))))

  private def signature = Signature.derived[ViewAsk, ViewAnswer]("fix", "Fix the code.")

  private def ask(text: String): ViewAsk = ViewAsk("FAKE-Q", Code["scala"](text))

  private def run[A](model: Script)(body: RuntimeContext ?=> A): A =
    RuntimeEnvironment.withSettings(RuntimeContext(lm = Some(model), adapter = Some(ChatAdapter()))) {
      body(using RuntimeEnvironment.current)
    }

  private def fenced(text: String): String = s"```scala\n$text\n```"

  private def structural(text: String): DynamicValue = DynamicValues.record("text" -> DynamicValues.string(text))

  private def reply(fields: (String, String)*): String =
    fields.map((name, value) => s"[[ ## $name ## ]]\n$value").mkString("", "\n\n", "\n\n[[ ## completed ## ]]")

  private def text(request: LmRequest, role: MessageRole): String =
    request.messages.filter(_.role == role).flatMap(_.text).mkString("\n")

  private def lastUser(request: LmRequest): String =
    request.messages.filter(_.role == MessageRole.User).lastOption.flatMap(_.text).getOrElse("")

  test("V4 Predict shows each formed field with its form, and the prediction and the trace stay structural") {
    val model           = Script(reply("explanation" -> "FAKE-OK", "fix" -> fenced("val b = 2")))
    val (result, trace) = run(model) {
      val predict = Predict(signature)
      (predict(ProgramCall(ask("val a = 1"))), RuntimeEnvironment.current.trace)
    }
    val prediction = result.fold(e => fail(e.message), identity)
    assertEquals(prediction.output, ViewAnswer("FAKE-OK", Code["scala"]("val b = 2")))
    assertEquals(DynamicValues.recordGet(prediction.raw.values, "fix"), Some(structural("val b = 2")))
    val request = model.requests.head
    val system  = text(request, MessageRole.System)
    assert(system.contains("`context` (Code): "), system)
    assert(system.contains("Type description of Code: Source code in scala."), system)
    assert(system.contains("must be the source code in one ```scala fence"), system)
    assert(lastUser(request).contains(fenced("val a = 1")), lastUser(request))
    assert(!lastUser(request).contains("\"text\""), lastUser(request))
    // The trace holds the structural record of each value.
    val entry = trace.lastOption.getOrElse(fail("no trace entry"))
    assertEquals(DynamicValues.recordGet(entry.inputs, "context"), Some(structural("val a = 1")))
    assertEquals(DynamicValues.recordGet(entry.outputs, "fix"), Some(structural("val b = 2")))
  }

  test("V6 a demo of structural records shows each formed field with its form") {
    val demo = Example(values =
      DynamicValues.mergeRecords(
        signature.inputShape.encode(ask("val d = 0")),
        signature.outputShape.encode(ViewAnswer("FAKE-E0", Code["scala"]("val e = 0")))
      )
    ).withInputs(Set("question", "context"))
    val model = Script(reply("explanation" -> "FAKE-OK", "fix" -> fenced("val b = 2")))
    run(model)(Predict(signature, demos = Vector(demo))(ProgramCall(ask("val a = 1"))))
      .fold(e => fail(e.message), identity): Unit
    val all = model.requests.head.messages.flatMap(_.text).mkString("\n")
    Vector("val d = 0", "val e = 0", "val a = 1").foreach(code => assert(all.contains(fenced(code)), all))
    assert(!all.contains("\"text\""), all)
  }

  test("V7 a failed read of a formed output gets the fallback adapter, which has the same view") {
    val chat  = reply("explanation" -> "FAKE-OK", "fix" -> "```python\nx = 1\n```")
    val json  = """{"explanation": "FAKE-OK", "fix": "```scala\nval z = 3\n```"}"""
    val model = Script(chat, json)
    val out   = run(model)(Predict(signature)(ProgramCall(ask("val a = 1")))).fold(e => fail(e.message), _.output)
    assertEquals(out, ViewAnswer("FAKE-OK", Code["scala"]("val z = 3")))
    assertEquals(model.requests.size, 2)
    model.requests.foreach(request => assert(lastUser(request).contains(fenced("val a = 1")), lastUser(request)))
  }

  test("V5 ChainOfThought keeps the forms of the fields of the user") {
    val model = Script(reply("reasoning" -> "FAKE-R", "explanation" -> "FAKE-OK", "fix" -> fenced("val c = 3")))
    val out   = run(model)(ChainOfThought(signature)(ProgramCall(ask("val a = 1")))).fold(e => fail(e.message), _.output)
    assertEquals(out.reasoning, "FAKE-R")
    assertEquals(out.fix, Code["scala"]("val c = 3"))
    val request = model.requests.head
    assert(text(request, MessageRole.System).contains("`fix` (Code): "), text(request, MessageRole.System))
    assert(lastUser(request).contains(fenced("val a = 1")), lastUser(request))
  }

  test("V5 the signatures of ReAct keep the forms of the inputs, and the extractor keeps the forms of the outputs") {
    val react = ReAct(signature, tools = Vector.empty)
    assertEquals(react.reactSignature.view.forms.keySet, Set("context"))
    assertEquals(react.extractorSignature.view.forms.keySet, Set("context", "fix"))
  }
