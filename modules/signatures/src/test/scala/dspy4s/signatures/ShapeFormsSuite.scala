package dspy4s.signatures

import dspy4s.core.contracts.{DynamicValues, FieldSpec}
import dspy4s.core.prompt.{Code, InputType, OutputType, PromptView, Read, Render}
import munit.FunSuite
import zio.blocks.schema.{DynamicValue, Modifier}

/** A type with an input type and no output type. */
final case class FormNote(text: String)

object FormNote:
  given InputType[FormNote] = InputType("Note", None, Render.text.contramap[FormNote](note => s"NOTE: ${note.text}"))

final case class FormAsk(question: String, context: Code["scala"], note: FormNote)
final case class FormAnswer(explanation: String, fix: Code["scala"])
final case class FormRenamed(@Modifier.rename("source") context: Code["scala"])
final case class FormTransient(question: String, @Modifier.transient context: Code["scala"] = Code["scala"](""))
final case class FormPlain(question: String, count: Int)
final case class FormPlainOut(answer: String)
final case class FormMaybe(text: String, code: Option[Code["scala"]])

trait FormSpec extends Spec:
  def context: InputField[Code["scala"]]
  def fix: OutputField[Code["scala"]]

/** The derivation of the prompt view of a signature (docs/signatures/PROMPT_FORMS.md, 7.5): the search of givens where
  * the signature is derived, the view by the wire names, the union for a composed shape (V5), `withInputForm` and
  * `withOutputForm`, and the agreement of the codec of a form with the record (V1, V2 and V4 on a derived signature).
  */
final class ShapeFormsSuite extends FunSuite:

  private def fenced(text: String): String = s"```scala\n$text\n```"

  private def signature = Signature.derived[FormAsk, FormAnswer]("fix")

  private def shown(view: PromptView, record: DynamicValue.Record, name: String): Option[DynamicValue] =
    view.show(record).toOption.flatMap(DynamicValues.recordGet(_, name))

  // ── The search ──

  test("the derivation gives a form to each field whose type has one, by the wire name of the field") {
    val view = signature.view
    assertEquals(view.forms.keySet, Set("context", "note", "fix"))
    assertEquals(view.forms.get("context").map(_.name), Some("Code"))
    assertEquals(view.forms.get("note").map(_.name), Some("Note"))
    // An input has no read. An output has one.
    assert(view.forms.get("context").exists(_.read.isEmpty))
    assert(view.forms.get("fix").exists(_.read.isDefined))
    assertEquals(Signature.derived[FormRenamed, FormAnswer]("x").view.forms.keySet, Set("source", "fix"))
  }

  test("a transient field gets no form, because the record does not hold it") {
    assertEquals(Shape.canonicalInput[FormTransient].view.forms.keySet, Set.empty[String])
  }

  test("B1 a signature with no formed field has the empty view") {
    assert(Signature.derived[FormPlain, FormPlainOut]("x").view.isEmpty)
    assert(Signature.fromString("question -> answer").view.isEmpty)
  }

  test("the signature macros find the forms of the fields of their named tuples") {
    val fromType = Signature.fromType[(question: String, context: Code["scala"]) => (fix: Code["scala"])]
    assertEquals(fromType.view.forms.keySet, Set("context", "fix"))
    assertEquals(Signature.of[FormSpec].view.forms.keySet, Set("context", "fix"))
  }

  test("E7 a given in scope where the signature is derived gives another form of a type") {
    given InputType[Code["scala"]] = InputType("Source", None, Render.text.contramap[Code["scala"]](_.text))
    val view                       = Signature.derived[FormAsk, FormAnswer]("fix").view
    assertEquals(view.forms.get("context").map(_.name), Some("Source"))
    // The search of an output looks for an `OutputType`, so the given input type does not apply.
    assertEquals(view.forms.get("fix").map(_.name), Some("Code"))
  }

  test("an output field whose type has an InputType and no OutputType does not compile") {
    val errors = compileErrors("Signature.derived[FormPlain, FormAsk](\"x\")")
    assert(
      errors.contains("The output field note has a type with an InputType and no OutputType"),
      errors
    )
  }

  // ── The codec of a form agrees with the record ──

  private def texts = Vector("val a = 1", "", "  val b = 2  ", "line 1\nline 2", "\"quoted\" \\ text", "λ → ü")

  test("V1 the text of a formed input of a derived signature is the render of its value") {
    texts.foreach { text =>
      val record = signature.inputShape.encode(FormAsk("FAKE-Q", Code["scala"](text), FormNote("FAKE-N")))
      assertEquals(shown(signature.view, record, "context"), Some(DynamicValues.string(fenced(text))), text)
      assertEquals(shown(signature.view, record, "note"), Some(DynamicValues.string("NOTE: FAKE-N")))
      assertEquals(shown(signature.view, record, "question"), Some(DynamicValues.string("FAKE-Q")))
    }
  }

  test("V2 and V4 the read of a formed output is a structural value that the output shape decodes") {
    texts.map(_.strip).filter(text => !text.contains("\r")).foreach { text =>
      val reply = DynamicValues.recordFromEntries(Vector(
        "explanation" -> DynamicValues.string("FAKE-E"),
        "fix"         -> DynamicValues.string(fenced(text))
      ))
      val read = signature.view.read(reply).fold(e => fail(e.message), identity)
      assertEquals(
        DynamicValues.recordGet(read, "fix"),
        Some(DynamicValues.record("text" -> DynamicValues.string(text)))
      )
      assertEquals(signature.outputShape.decode(read), Right(FormAnswer("FAKE-E", Code["scala"](text))))
      // The record that the output shape encodes is the record that the read gives.
      assertEquals(signature.outputShape.encode(FormAnswer("FAKE-E", Code["scala"](text))), read)
    }
  }

  // ── C2: the form of an optional field ──

  test("C2 an optional field gets the form of Option, and its codec agrees with the record") {
    val maybe = Signature.derived[FormPlain, FormMaybe]("x")
    val form  = maybe.view.forms.get("code").getOrElse(fail("no form of code"))
    assertEquals(form.name, "Code")
    assertEquals(form.note, Some("the source code in one ```scala fence, or empty for no value"))
    assertEquals(maybe.outputShape.fieldSpecs.find(_.name == "code").map(_.optional), Some(true))
    def reply(code: String) =
      DynamicValues.recordFromEntries(Vector(
        "text" -> DynamicValues.string("FAKE-T"),
        "code" -> DynamicValues.string(code)
      ))
    def read(code: String) = maybe.view.read(reply(code)).fold(e => fail(e.message), identity)
    // A null text is no value, so the record holds a null, as the encode of None gives.
    Vector("", "None", "n/a", " NULL ").foreach { empty =>
      assertEquals(DynamicValues.recordGet(read(empty), "code"), Some(DynamicValue.Null), empty)
      assertEquals(maybe.outputShape.decode(read(empty)), Right(FormMaybe("FAKE-T", None)))
      assertEquals(maybe.outputShape.encode(FormMaybe("FAKE-T", None)), read(empty))
    }
    val some = read(fenced("val a = 1"))
    assertEquals(
      DynamicValues.recordGet(some, "code"),
      Some(DynamicValues.record("text" -> DynamicValues.string("val a = 1")))
    )
    assertEquals(maybe.outputShape.decode(some), Right(FormMaybe("FAKE-T", Some(Code["scala"]("val a = 1")))))
    assertEquals(maybe.outputShape.encode(FormMaybe("FAKE-T", Some(Code["scala"]("val a = 1")))), some)
    // The record of a value shows in its fence, and a null shows nothing.
    assertEquals(shown(maybe.view, some, "code"), Some(DynamicValues.string(fenced("val a = 1"))))
    assertEquals(maybe.view.docs(read("")).map(_.map(_._1)), Right(Vector.empty))
  }

  // ── V5: the view of a composed shape ──

  test("V5 the view of a pair is the union of the views of its two parts") {
    val pair = Shape.pair(Shape.canonicalInput[FormAsk], Shape.canonicalInput[FormRenamed])
    assertEquals(pair.view.forms.keySet, Set("context", "note", "source"))
  }

  test("V5 a composed signature has the union of the views of its parts") {
    val base       = signature
    val names      = base.view.forms.keySet
    val appended   = base.appendInput(FieldSpec("trajectory"))
    val prepended  = base.prependOutput("reasoning", FieldSpec("reasoning"))
    val attempts   = base.appendInputs(Vector(FieldSpec("attempt_1"), FieldSpec("attempt_2"))).signature
    val withOthers = base.withOutputs(Vector(FieldSpec("next")), Shape.string(FieldSpec("next"), "x"))
    assertEquals(appended.view.forms.keySet, names)
    assertEquals(prepended.view.forms.keySet, names)
    assertEquals(attempts.view.forms.keySet, names)
    assertEquals(withOthers.view.forms.keySet, Set("context", "note"))
    assertEquals(appended.prependOutput("reasoning", FieldSpec("reasoning")).view.forms.keySet, names)
  }

  // ── withInputForm and withOutputForm ──

  private def bare: InputType[Code["scala"]] =
    InputType("Bare", Some("Bare code."), Render.text.contramap[Code["scala"]](_.text))

  private def bareOut: OutputType[Code["scala"]] =
    OutputType("BareOut", None, Render.text.contramap[Code["scala"]](_.text), Read.text.map(Code["scala"](_)), None)

  test("withInputForm and withOutputForm change the form of one field, and keep the others") {
    val changed = signature.withInputForm("context", bare).withOutputForm("fix", bareOut)
    assertEquals(changed.view.forms.get("context").map(_.name), Some("Bare"))
    assertEquals(changed.view.forms.get("fix").map(_.name), Some("BareOut"))
    assertEquals(changed.view.forms.get("note").map(_.name), Some("Note"))
    val record = changed.inputShape.encode(FormAsk("FAKE-Q", Code["scala"]("val c = 3"), FormNote("N")))
    assertEquals(shown(changed.view, record, "context"), Some(DynamicValues.string("val c = 3")))
    // The layout and the codec stay.
    assertEquals(changed.layout, signature.layout)
    assertEquals(changed.inputShape.decode(record), signature.inputShape.decode(record))
  }

  test("the last withInputForm of a field wins") {
    val other: InputType[Code["scala"]] = InputType("Other", None, Render.text.contramap[Code["scala"]](_.text))
    val twice                           = signature.withInputForm("context", bare).withInputForm("context", other)
    assertEquals(twice.view.forms.get("context").map(_.name), Some("Other"))
    assertEquals(twice.view.forms.keySet, signature.view.forms.keySet)
  }

  test("withInputForm takes the name in the code, and the view has the wire name") {
    assertEquals(
      Signature.derived[FormRenamed, FormAnswer]("x").withInputForm("context", bare).view.forms.get("source")
        .map(_.name),
      Some("Bare")
    )
  }

  test("withInputForm does not compile for a field that the inputs do not have, or of another type") {
    val unknown = compileErrors("signature.withInputForm(\"fix\", bare)")
    assert(unknown.contains("have no field fix"), unknown)
    val other = compileErrors("Signature.derived[FormPlain, FormAnswer](\"x\").withInputForm(\"question\", bare)")
    assert(other.contains("The field question of the inputs has the type String"), other)
    val composed = compileErrors("signature.appendInput(FieldSpec(\"t\")).withInputForm(\"context\", bare)")
    assert(composed.contains("have no field context"), composed)
  }
