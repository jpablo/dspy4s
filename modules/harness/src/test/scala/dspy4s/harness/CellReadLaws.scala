package dspy4s.harness

import dspy4s.core.contracts.{DynamicValues, Reasoning}
import org.scalacheck.{Gen, Prop}

/** The reads of a code field before round 6 (2026-11-30): `HarnessEffects.unfenced` and `HarnessEffects.NoCode`, with
  * no change. The reference of C3 (docs/signatures/PROMPT_FORMS.md, 7.9).
  */
object OldCellRead:

  /** The texts of a code field that held no code. */
  private val NoCode: Set[String] = Set("", "null", "None")

  /** One outer fence around a whole text, with the end ``` on a line of its own or after the last line of the code. */
  private val Fence = """(?s)```[\w+-]*[ \t]*\r?\n(.*?)\r?\n?```""".r

  private def unfenced(field: String): String =
    field.strip match
      case Fence(code) => code
      case _           => field

  /** The code of a code field `field`, or none. */
  def read(field: String): Option[String] = Some(unfenced(field)).filterNot(c => NoCode.contains(c.strip))

/** C3 (docs/signatures/PROMPT_FORMS.md, 7.9): the read of the code field of a policy step through the view of the
  * policy signature gives the code of the reads before round 6 ([[OldCellRead]]), but for the cases of the table of
  * 7.9. The generator makes texts of each kind of the table, and texts of the kinds that do not change. A text is a
  * code field as the chat adapter gives it, with no white space at its two ends. For each kind that changes, the law
  * states the new result.
  */
class CellReadLaws extends munit.ScalaCheckSuite:

  override def scalaCheckTestParameters = super.scalaCheckTestParameters.withMinSuccessfulTests(1_000)

  private def signature = Harness.policySignature[String](Harness.policyInstructions)

  /** The cell of a step whose code field is `field`, through the view of the policy signature, its output shape and
    * `PolicyStep.cell`. A failed read is `Left`.
    */
  private def read(field: String): Either[String, Option[String]] =
    val record = DynamicValues.recordFromEntries(Vector(
      "reasoning" -> DynamicValues.string(""),
      "text"      -> DynamicValues.string("FAKE-TEXT"),
      "code"      -> DynamicValues.string(field)
    ))
    signature.view.read(record).flatMap(signature.outputShape.decode).map(_.cell).left.map(_.message)

  // ── The generator ──

  /** A line of code with no white space at its start, and no ``` at its start. */
  private val genFirst: Gen[String] =
    Gen.oneOf("val x = 1", "submit(\"42\")", "val mark = \"```\"", "def f(a: Int): Int =", "println(x)")

  /** A line of code after the first one: it can have white space at its start, and it can be empty. */
  private val genLine: Gen[String] = Gen.oneOf(genFirst, Gen.oneOf("  a + 1", "    println(x)", "", "// a ``` mark"))

  /** Code with no white space at its two ends: a first line, some lines, and a last line that is not empty. */
  private val genCode: Gen[String] =
    for
      first <- genFirst
      lines <- Gen.listOfN(3, genLine).flatMap(ls => Gen.choose(0, 3).map(ls.take))
      last  <- Gen.oneOf(Gen.const(Vector.empty[String]), genFirst.map(Vector(_)))
    yield (first +: (lines.toVector ++ last)).reverse.dropWhile(_.isBlank).reverse.mkString("\n")

  /** The first line of a fence of the cell: scala in any case, or no language, with white space at its end. */
  private val genOpen: Gen[String] = Gen.oneOf("```scala", "```", "```Scala", "```SCALA", "```scala  ")

  private val genProse: Gen[String] = Gen.oneOf("Here is the cell:", "I will look first.", "Run it.")

  /** A kind of the table of 7.9: a text, and the new result, or none for the kinds that do not change. */
  private final case class Case(name: String, text: String, changed: Option[Either[Unit, Option[String]]])

  private val genCase: Gen[Case] = Gen.oneOf(
    // The kinds that do not change.
    genCode.map(code => Case("plain code", code, None)),
    for open <- genOpen; code <- genCode yield Case("one fence around the code", s"$open\n$code\n```", None),
    Gen.oneOf("", "null", "None").map(text => Case("a null text of before", text, None)),
    genOpen.map(open => Case("an empty fence", s"$open\n```", None)),
    // Row 1: text and then a fence, or a fence and then text.
    for prose <- genProse; open <- genOpen; code <- genCode; after <- Gen.oneOf(true, false)
    yield
      val fence = s"$open\n$code\n```"
      Case("text and a fence", if after then s"$fence\n$prose" else s"$prose\n$fence", Some(Right(Some(code))))
    ,
    // Row 2: a fence of another language.
    for code <- genCode; language <- Gen.oneOf("python", "bash", "java")
    yield Case("a fence of another language", s"```$language\n$code\n```", Some(Left(()))),
    // Row 3: the null texts that the reads before round 6 took as code.
    Gen.oneOf("n/a", "N/A", "NONE", "none", "NULL", "Null").map(text =>
      Case("another null text", text, Some(Right(None)))
    ),
    // Row 4: a line that starts with ```, and no fence.
    for code <- genCode; at <- Gen.choose(0, 1) yield
      val lines = code.linesIterator.toVector
      Case("a fence line and no fence", (lines.take(at) ++ ("```" +: lines.drop(at))).mkString("\n"), Some(Left(())))
    ,
    // Row 5: white space at the start of the code in a fence, or empty lines at its two ends.
    for open <- genOpen; code <- genCode; indent <- Gen.oneOf("  ", "\n", "  \n")
    yield Case("white space at the ends of a fenced code", s"$open\n$indent$code\n\n```", Some(Right(Some(code)))),
    // Row 7: only fence lines, with no line of code. The experiment of 2026-11-30 found these forms at a step with
    // no code.
    Gen.oneOf("```", "``````", "```scala", "```\n\n```\n```").map(text =>
      Case("only fence lines", text, Some(Right(None)))
    ),
    // Row 6: the end ``` after the last line of the code, on the same line.
    for open <- genOpen; code <- genCode
    yield Case("the end of the fence on the last line of the code", s"$open\n$code```", Some(Left(())))
  )

  property("C3 the new read gives the code of the reads before round 6, but for the cases of the table of 7.9") {
    Prop.forAll(genCase) { c =>
      val now = read(c.text)
      val ok  = c.changed match
        case None           => now == Right(OldCellRead.read(c.text))
        case Some(Left(_))  => now.isLeft && OldCellRead.read(c.text).isDefined
        case Some(Right(v)) => now == Right(v) && OldCellRead.read(c.text) != v
      Prop(ok) :| s"${c.name}: ${c.text.replace("\n", "\\n")} -> $now, before ${OldCellRead.read(c.text)}"
    }
  }

  test("C3 the policy step keeps a code with a fence inside a string, and a null text is no code") {
    assertEquals(read("val mark = \"```\"\nsubmit(mark)"), Right(Some("val mark = \"```\"\nsubmit(mark)")))
    assertEquals(read(""), Right(None))
    assertEquals(read("None"), Right(None))
    assertEquals(PolicyStep(Reasoning(""), "", None).code, None)
  }
