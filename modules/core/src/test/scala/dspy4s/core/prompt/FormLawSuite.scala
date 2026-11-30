package dspy4s.core.prompt

import dspy4s.algebra.IsEq
import dspy4s.core.contracts.{DspyError, DynamicValues, LenientValues, ValidationError}
import org.scalacheck.{Gen, Prop}
import zio.blocks.schema.DynamicValue

/** The laws of `Read`, `Form`, the field types and `PromptView` (docs/signatures/PROMPT_FORMS.md, 6.2 and 7.6). Each
  * property runs one `@Law` statement over generated values.
  *
  * The texts of the replies come from lines that a model can write: code, prose, fence lines of several languages,
  * fence lines with white space, a ``` in a line, and the two kinds of line end. Two values are equal when `equals`
  * says so: a read gives an `Either`, and a view holds the same forms.
  */
class FormLawSuite extends munit.ScalaCheckSuite:

  private type Scala = Code["scala"]

  private def holds[A](eq: IsEq[A]): Boolean = eq.lhs.equals(eq.rhs)

  // ── Generators ──

  private val replyLines = Vector(
    "val x = 1",
    "  def f(a: Int): Int = a + 1",
    "Here is the fix:",
    "```scala",
    "```scala   ",
    "  ```scala",
    "```Scala",
    "```SCALA",
    "```python",
    "```",
    "  ```  ",
    "a line with ``` in it",
    "",
    "   ",
    "\t"
  )

  private val genReply: Gen[String] =
    for
      n     <- Gen.choose(0, 8)
      lines <- Gen.listOfN(n, Gen.oneOf(replyLines))
      end   <- Gen.oneOf("\n", "\r\n")
    yield lines.mkString(end)

  /** A text with no line of ``` and no fence line of scala, for the parts around a fence (Q3). */
  private val genPlain: Gen[String] =
    Gen.listOf(Gen.oneOf("val x = 1", "prose", "", "  a line with ``` in it")).map(_.mkString("\n"))

  private val genText: Gen[String] = Gen.oneOf(Gen.alphaNumStr, genReply, Gen.const("  x  "))

  private val functions: Vector[String => String] = Vector(identity, _.reverse, _.toUpperCase, s => s + "!")

  private val baseReads: Vector[Read[String]] = Vector(
    Read.text,
    Read.fence("scala"),
    Read.fence(""),
    Read.never,
    Read.fail("FAKE-ERROR"),
    Read.text.emap(s => if s.isEmpty then Left(ReadError("empty")) else Right(s))
  )

  private def genReadOf(depth: Int): Gen[Read[String]] =
    if depth <= 0 then Gen.oneOf(baseReads)
    else
      Gen.frequency(
        3 -> Gen.oneOf(baseReads),
        2 -> (for a <- genReadOf(depth - 1); b <- genReadOf(depth - 1) yield a.orElse(b)),
        1 -> (for f <- Gen.oneOf(functions); r <- genReadOf(depth - 1) yield r.map(f))
      )

  private val genRead: Gen[Read[String]] = Gen.choose(0, 2).flatMap(genReadOf)

  // ── The codec of a Code field in a record, for the laws of the view ──

  private val scala: OutputType[Scala] = summon[OutputType[Scala]]

  private def encode(code: Scala): DynamicValue = DynamicValues.record("text" -> DynamicValues.string(code.text))

  private def decode(value: DynamicValue): Either[DspyError, Scala] =
    value match
      case record: DynamicValue.Record =>
        DynamicValues.recordGet(record, "text").flatMap(DynamicValues.asString).map(Code["scala"](_))
          .toRight(ValidationError("no text"))
      case _ => Left(ValidationError("not a record"))

  private val forms: Vector[FieldForm] = Vector(
    FieldForm.output(scala)(decode, encode),
    FieldForm.input(scala)(decode),
    FieldForm.input(InputType[Scala]("Snippet", None, Render.text.contramap[Scala](_.text)))(decode)
  )

  private val genView: Gen[PromptView] =
    Gen.listOf(Gen.zip(Gen.oneOf("a", "b", "c"), Gen.oneOf(forms))).map(pairs => PromptView(pairs.toMap))

  private val genRecord: Gen[DynamicValue.Record] =
    Gen.listOf(Gen.zip(Gen.oneOf("x", "y", "fix"), Gen.alphaNumStr)).map(pairs =>
      DynamicValues.recordFromEntries(pairs.toMap.toVector.map((k, v) => k -> DynamicValues.string(v)))
    )

  // ── Read ──

  property("Q1 map of the identity is the same read, and two maps are one map of the composition") {
    Prop.forAll(genRead, Gen.oneOf(functions), Gen.oneOf(functions), genText) { (r, f, g, s) =>
      holds(Read.laws.mapIdentity(r, s)) && holds(Read.laws.mapComposition(r, f, g, s))
    }
  }
  property("Q2 orElse is a monoid with the identity never, and a failure keeps the errors of the two reads") {
    Prop.forAll(genRead, genRead, genRead, genText) { (a, b, c, s) =>
      val m                                   = Read.monoid[String]
      def at(eq: IsEq[Read[String]]): Boolean = eq.lhs.read(s).equals(eq.rhs.read(s))
      at(m.associativity(a, b, c)) && at(m.identityLeft(a)) && at(m.identityRight(a)) &&
      holds(Read.laws.orElseErrors("FAKE-A", "FAKE-B", s))
    }
  }
  property("Q3 a fence of the language gives its body with no white space at its two ends") {
    Prop.forAll(Gen.oneOf("scala", ""), genPlain, genPlain, genText) { (language, before, body, after) =>
      holds(Read.laws.fenceBody(language, before, body, after))
    }
  }
  property("Q4 the text read is the text with no white space at its two ends") {
    Prop.forAll(genText)(s => holds(Read.laws.textStrip(s)))
  }

  /** The null texts of `LenientValues.NullTexts`, in several cases and with white space. */
  private val genNullText: Gen[String] =
    for
      text  <- Gen.oneOf("", "null", "NULL", "None", "none", "n/a", "N/A")
      space <- Gen.oneOf("", " ", "\n", " \t ")
    yield s"$space$text$space"

  property("Q5 option reads a null text as no value, and each other text as Some of the read") {
    Prop.forAll(genRead, genNullText, genText) { (r, empty, s) =>
      holds(Read.laws.optionNull(r, empty)) &&
      (LenientValues.isNullText(s) || holds(Read.laws.optionSome(r, s)))
    }
  }

  test("Q3 a text with no fence of the language fails, and the first fence wins") {
    assert(Read.fence("scala").read("no fence\n```python\nx\n```").isLeft)
    assert(Read.fence("scala").read("```scala\nnot closed").isLeft)
    assertEquals(Read.fence("scala").read("```scala\n a \n```\n```scala\nb\n```"), Right("a"))
  }

  test("Q3 the read finds the fences as Markdown does: a fence line in a fence starts no fence") {
    // The line ```scala is in the body of the python fence.
    assert(Read.fence("scala").read("```python\n```scala\nx\n```").isLeft)
    // In a fence, a line of ``` and a word is a part of the body.
    assertEquals(Read.fence("scala").read("```scala\n```python\n```"), Right("```python"))
    // The end of the scala fence is no start of a fence with no language.
    assertEquals(Read.fence("").read("```scala\na\n```\n```\nb\n```"), Right("b"))
    assertEquals(Read.fenceWhere("any")(_ => true).read("text\n```sh\nls\n```"), Right("ls"))
    assertEquals(
      Read.fenceWhere("FAKE")(_ => false).read("```\nx\n```"),
      Left(Vector(ReadError("the text has no FAKE fence")))
    )
  }

  // ── Form and Code ──

  property("F1 the round trip of Code holds on each value that its read gives") {
    Prop.forAll(genReply)(s => holds(Form.laws.roundTrip(scala.form, s)))
  }
  property("F2 imap keeps the round trip of Code, with the text of the code as the value") {
    Prop.forAll(genReply) { s =>
      holds(Form.laws.imapRoundTrip(scala.form, (c: Scala) => c.text, (t: String) => Code["scala"](t), s))
    }
  }

  test("Code: the render shows one fence of the language, and the type has its name, description and note") {
    assertEquals(scala.render.render(Code["scala"]("val x = 1")).layout, "```scala\nval x = 1\n```")
    assertEquals(scala.name, "Code")
    assertEquals(scala.description, Some("Source code in scala."))
    assertEquals(scala.note, Some("the source code in one ```scala fence"))
  }

  test("Code: the read takes the body of the fence, else the plain text, and refuses a text with another fence") {
    def read(s: String) = scala.read.read(s).map(_.text)
    assertEquals(read("Here is the fix:\n```scala\nval x = 1\n```\nDone."), Right("val x = 1"))
    assertEquals(read("  val x = 1  "), Right("val x = 1"))
    assertEquals(read("a\r\nb"), Right("a\nb"))
    assert(read("```python\nx = 1\n```").isLeft)
    // The read of the history gives the value of the reply again (F1).
    val value = scala.read.read("```scala\nval y = 2\n```").getOrElse(fail("no value"))
    assertEquals(scala.read.read(scala.render.render(value).layout), Right(value))
  }

  test("C1 Code: the read takes a fence with the language in any case, else a fence with no language") {
    def read(s: String) = scala.read.read(s).map(_.text)
    assertEquals(read("```Scala\nval x = 1\n```"), Right("val x = 1"))
    assertEquals(read("Here:\n```SCALA\nval x = 1\n```"), Right("val x = 1"))
    assertEquals(read("```\nval x = 1\n```"), Right("val x = 1"))
    // A fence of the language wins over an earlier fence with no language.
    assertEquals(read("```\nout\n```\n```scala\nval x = 1\n```"), Right("val x = 1"))
    // A fence of another language is no fence of the code, also before a fence with no language.
    assertEquals(read("```python\nx = 1\n```\n```\nval x = 1\n```"), Right("val x = 1"))
    assert(read("```python\nx = 1\n```").isLeft)
    assert(read("```\nnot closed").isLeft)
  }

  test("C1 Code: a text with no line of code, only fence lines, is the empty code") {
    // A model at a step with no code wrote these forms (the experiment of 2026-11-30, PROMPT_FORMS.md, 7.9).
    def read(s: String) = scala.read.read(s).map(_.text)
    Vector("```", "``````", "```scala\n```", "```\n\n```", "  ```  \n\n", "```scala").foreach { s =>
      assertEquals(read(s), Right(""), s)
      assert(holds(Form.laws.roundTrip(scala.form, s)), s)
    }
    // A line of code and a fence line that ends no fence stay an error.
    assert(read("val x = 1\n```").isLeft)
    assert(read("```\nval x = 1").isLeft)
  }

  // ── Option ──

  private def optionalScala: OutputType[Option[Scala]] = summon[OutputType[Option[Scala]]]

  property("C1 F1 for Code also for a reply with a fence with no language or with the language in another case") {
    val genFenced =
      for
        open  <- Gen.oneOf("```", "```Scala", "```SCALA", "  ```  ")
        body  <- genPlain
        after <- genReply
      yield s"$open\n$body\n```\n$after"
    Prop.forAll(genFenced)(s => scala.read.read(s).isRight && holds(Form.laws.roundTrip(scala.form, s)))
  }

  property("C2 F1 holds for Option[Code], with the null texts too") {
    Prop.forAll(Gen.oneOf(genReply, genNullText))(s => holds(Form.laws.roundTrip(optionalScala.form, s)))
  }

  test("C2 the form of Option: no value for a null text and no text for no value, with the name of the type") {
    def read(s: String) = optionalScala.read.read(s)
    assertEquals(read(""), Right(None))
    assertEquals(read("  N/A "), Right(None))
    assertEquals(read("None"), Right(None))
    assertEquals(read("```scala\nval x = 1\n```"), Right(Some(Code["scala"]("val x = 1"))))
    assert(read("```python\nx\n```").isLeft)
    assertEquals(optionalScala.render.render(None), Doc.empty)
    assertEquals(optionalScala.render.render(Some(Code["scala"]("x"))), scala.render.render(Code["scala"]("x")))
    assertEquals(optionalScala.name, "Code")
    assertEquals(optionalScala.description, scala.description)
    assertEquals(optionalScala.note, Some("the source code in one ```scala fence, or empty for no value"))
    val noNote = OutputType[String]("Plain", None, Render.text, Read.text, None)
    assertEquals(OutputType.option(noNote).note, None)
  }

  test("C2 an optional input finds the input form of the type, with no text for no value") {
    val input = summon[InputType[Option[Scala]]]
    assertEquals(input.name, "Code")
    assertEquals(input.description, scala.description)
    assertEquals(input.render.render(None), Doc.empty)
    assertEquals(input.render.render(Some(Code["scala"]("x"))), scala.render.render(Code["scala"]("x")))
    val snippet = InputType[Scala]("Snippet", None, Render.text.contramap[Scala](_.text))
    assertEquals(InputType.option(snippet).render.render(Some(Code["scala"]("x"))).layout, "x")
  }

  // ── PromptView ──

  property("V0 the views are a monoid under ++, and for a name in two views the left one wins") {
    Prop.forAll(genView, genView, genView, Gen.oneOf("a", "b", "c", "d")) { (a, b, c, name) =>
      val m = PromptView.monoid
      holds(m.associativity(a, b, c)) && holds(m.identityLeft(a)) && holds(m.identityRight(a)) &&
      holds(PromptView.laws.leftWins(a, b, name))
    }
  }
  property("V1 the text of a formed input field is the layout of the render of its value") {
    Prop.forAll(genText, genRecord) { (text, rest) =>
      holds(PromptView.laws.showRender(scala, decode, encode, "fix", Code["scala"](text), rest))
    }
  }
  property("V2 the decode of a read output is the read of its type") {
    Prop.forAll(genReply)(text => holds(PromptView.laws.readDecode(scala, decode, encode, "fix", text)))
  }
  property("V3 the read of the shown value of a read record gives that record again") {
    val view = PromptView(Map("fix" -> FieldForm.output(scala)(decode, encode)))
    Prop.forAll(genReply, Gen.alphaNumStr) { (reply, other) =>
      val values = DynamicValues.recordFromEntries(
        Vector("fix" -> DynamicValues.string(reply), "other" -> DynamicValues.string(other))
      )
      holds(PromptView.laws.viewRoundTrip(view, values))
    }
  }

  /** A record for the views of `genView`: each value is a code record, a null or a text, and only a formed name with a
    * text fails to decode.
    */
  private def genValues(texts: Boolean): Gen[DynamicValue.Record] =
    val value = Gen.frequency(
      4                        -> genText.map(text => encode(Code["scala"](text))),
      1                        -> Gen.const(DynamicValue.Null),
      (if texts then 1 else 0) -> Gen.alphaNumStr.map(DynamicValues.string)
    )
    Gen.listOf(Gen.zip(Gen.oneOf("a", "b", "c", "d"), value)).map(pairs =>
      DynamicValues.recordFromEntries(pairs.toMap.toVector.sortBy(_._1).reverse)
    )

  property("V9 show is the layout of docs, also when a value does not decode") {
    Prop.forAll(genView, genValues(texts = true))((view, values) => holds(PromptView.laws.showDocs(view, values)))
  }

  property("V9b docs has one Doc for each formed field with a value, in the order of the record") {
    Prop.forAll(genView, genValues(texts = false))((view, values) => holds(PromptView.laws.docsNames(view, values)))
  }

  test("V10 a text input type has the name of a String field, no description, and its render") {
    val render = Render.text.contramap[Scala](_.text)
    val t      = InputType.text(render)
    assertEquals(t.name, "string")
    assertEquals(t.description, None)
    assertEquals(t.render.render(Code["scala"]("val a = 1")), render.render(Code["scala"]("val a = 1")))
  }

  test("PromptView: the empty view changes nothing, a null stays, and a value that does not decode is an error") {
    val values = DynamicValues.recordFromEntries(Vector("fix" -> DynamicValues.string("x"), "n" -> DynamicValue.Null))
    assertEquals(PromptView.empty.show(values), Right(values))
    assertEquals(PromptView.empty.read(values), Right(values))
    val view = PromptView(Map("fix" -> FieldForm.output(scala)(decode, encode), "n" -> FieldForm.input(scala)(decode)))
    assert(view.show(values).left.exists(_.message.startsWith("The field fix: ")), view.show(values).toString)
    assertEquals(view.read(values).map(DynamicValues.recordGet(_, "n")), Right(Some(DynamicValue.Null)))
    assert(view.read(DynamicValues.recordFromEntries(Vector("fix" -> encode(Code["scala"]("x"))))).isLeft)
    val failed = view.read(DynamicValues.recordFromEntries(Vector("fix" -> DynamicValues.string("```python\nx\n```"))))
    assert(failed.left.exists(_.message.startsWith("The field fix: ")), failed.toString)
  }
