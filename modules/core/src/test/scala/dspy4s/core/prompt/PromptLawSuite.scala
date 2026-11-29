package dspy4s.core.prompt

import dspy4s.algebra.IsEq
import org.scalacheck.{Gen, Prop}

/** The laws of [[Doc]] and [[Render]] (docs/signatures/PROMPT_FORMS.md, 4.2 and 5.2). Each property runs one `@Law`
  * statement of `Doc.laws`, `Render.laws` or `Monoid` over generated values.
  *
  * The generators use only the public constructors, so each generated value is one that code can build. Two documents
  * are equal when their layouts and their outlines are equal: that is the equality of the case class. Two renders are
  * equal when they give equal documents at the generated value.
  */
class PromptLawSuite extends munit.ScalaCheckSuite:

  // ── Generators ──

  private val genSep: Gen[String]  = Gen.oneOf(Doc.Blank, Doc.Line, " ", "", ", ")
  private val genText: Gen[String] = Gen.oneOf("", "a", "bc", "line\nnext", " ", "x y")
  private val genName: Gen[String] = Gen.oneOf("p", "q", "r")

  private def genDocOf(depth: Int): Gen[Doc] =
    if depth <= 0 then genText.map(Doc.text)
    else
      Gen.frequency(
        1 -> Gen.const(Doc.empty),
        3 -> genText.map(Doc.text),
        3 -> (for sep <- genSep; a <- genDocOf(depth - 1); b <- genDocOf(depth - 1) yield Doc.join(sep)(a, b)),
        2 -> (for name <- genName; d <- genDocOf(depth - 1) yield Doc.label(name, d))
      )

  private val genDoc: Gen[Doc] = Gen.choose(0, 3).flatMap(genDocOf)

  private val genInt: Gen[Int]          = Gen.choose(-5, 5)
  private val genInts: Gen[Vector[Int]] = Gen.choose(0, 4).flatMap(n => Gen.listOfN(n, genInt)).map(_.toVector)

  private val functions: Vector[Int => Int] = Vector(identity, _ + 1, _ * 2, i => -i)
  private val genFunction: Gen[Int => Int]  = Gen.oneOf(functions)

  private val baseRenders: Vector[Render[Int]] = Vector(
    Render.text.contramap[Int](_.toString),
    Render[Int](i => Doc.text("n" * (i.abs % 3))),
    Render.empty,
    Render.text.contramap[Int](i => s"line $i\nnext").label("p")
  )

  private def genRenderOf(depth: Int): Gen[Render[Int]] =
    if depth <= 0 then Gen.oneOf(baseRenders)
    else
      Gen.frequency(
        3 -> Gen.oneOf(baseRenders),
        2 ->
          (for sep <- genSep; a <- genRenderOf(depth - 1); b <- genRenderOf(depth - 1)
          yield Render.join(sep)(a, b)),
        1 -> (for name <- genName; r <- genRenderOf(depth - 1) yield r.label(name)),
        1 -> (for f <- genFunction; r <- genRenderOf(depth - 1) yield r.contramap(f))
      )

  private val genRender: Gen[Render[Int]] = Gen.choose(0, 2).flatMap(genRenderOf)

  private val genTextRender: Gen[Render[String]] =
    Gen.oneOf(Render.text, Render.text.label("q"), Render.text.contramap[String](_.reverse))

  private def holds[A](eq: IsEq[A])(using CanEqual[A, A]): Boolean = eq.lhs == eq.rhs

  // ── The generator ──

  property("Generator: each generated document is well formed, and some have spans and some are empty") {
    val docs = Vector.fill(200)(genDoc.sample).flatten
    assert(docs.forall(Doc.wellFormed))
    assert(docs.exists(_.outline.nonEmpty) && docs.exists(_.isEmpty))
    Prop.passed
  }

  // ── Doc ──

  test("D1 the empty text is the empty document") {
    assert(holds(Doc.laws.emptyText))
  }
  property("D2 the join with each separator is a monoid") {
    Prop.forAll(genSep, genDoc, genDoc, genDoc) { (sep, a, b, c) =>
      val m = Doc.monoid(sep)
      holds(m.associativity(a, b, c)) && holds(m.identityLeft(a)) && holds(m.identityRight(a))
    }
  }
  property("D3 the text of a join is the texts with the separator between those that are not empty") {
    Prop.forAll(genSep, genText, genText)((sep, x, y) => holds(Doc.laws.joinText(sep, x, y)))
  }
  property("D4 a label does not change the text") {
    Prop.forAll(genName, genDoc)((name, d) => holds(Doc.laws.labelKeepsText(name, d)))
  }
  property("D5 the label of the empty document is the empty document") {
    Prop.forAll(genName)(name => holds(Doc.laws.labelEmpty(name)))
  }
  property("D6 a label adds one span on the whole text, and its name at the start of each path in it") {
    Prop.forAll(genName, genDoc)((name, d) => holds(Doc.laws.labelOutline(name, d)))
  }
  property("D7 a join keeps the spans of each side, and moves those of the right side after the left text") {
    Prop.forAll(genSep, genDoc, genDoc)((sep, a, b) => holds(Doc.laws.joinOutline(sep, a, b)))
  }
  property("D8 in each context, the span of a label covers the text of its part") {
    Prop.forAll(genSep, genDoc, genName, genDoc, genDoc) { (sep, before, name, d, after) =>
      holds(Doc.laws.spanCoversPart(sep, before, name, d, after))
    }
  }
  property("D9 each document is well formed") {
    Prop.forAll(genDoc)(d => holds(Doc.laws.isWellFormed(d)))
  }

  // ── Render ──

  property("R1 contramap of the identity is the same render") {
    Prop.forAll(genRender, genInt)((r, a) => holds(Render.laws.contramapIdentity(r, a)))
  }
  property("R2 two contramaps are one contramap of the composition") {
    Prop.forAll(genRender, genFunction, genFunction, genInt) { (r, f, g, c) =>
      holds(Render.laws.contramapComposition(r, f, g, c))
    }
  }
  property("R3 the join of renders with each separator is a monoid, point by point") {
    Prop.forAll(genSep, genRender, genRender, genRender, genInt) { (sep, a, b, c, value) =>
      val m                                  = Render.monoid[Int](sep)
      def at(eq: IsEq[Render[Int]]): Boolean = eq.lhs.render(value) == eq.rhs.render(value)
      at(m.associativity(a, b, c)) && at(m.identityLeft(a)) && at(m.identityRight(a))
    }
  }
  property("R3b a join of renders is the join of their documents") {
    Prop.forAll(genSep, genRender, genRender, genInt)((sep, a, b, v) => holds(Render.laws.joinPointwise(sep, a, b, v)))
  }
  property("R3c zip shows the two values of a pair as two blocks") {
    Prop.forAll(genRender, genTextRender, genInt, genText)((ra, rb, a, b) => holds(Render.laws.zipPair(ra, rb, a, b)))
  }
  property("R4 either shows a Left with the left render and a Right with the right render") {
    Prop.forAll(genRender, genTextRender, genInt, genText) { (left, right, a, b) =>
      holds(Render.laws.eitherLeft(left, right, a)) && holds(Render.laws.eitherRight(left, right, b))
    }
  }
  property("R5 option shows nothing for None, and the value of a Some with the render") {
    Prop.forAll(genRender, genInt) { (r, a) =>
      holds(Render.laws.optionNone(r)) && holds(Render.laws.optionSome(r, a))
    }
  }
  property("R6 each is a monoid homomorphism from Vector") {
    Prop.forAll(genSep, genRender, genInts, genInts) { (sep, r, xs, ys) =>
      holds(Render.laws.eachEmpty(sep, r)) && holds(Render.laws.eachConcat(sep, r, xs, ys))
    }
  }
  property("R9 the label of a render is the label of each of its documents") {
    Prop.forAll(genRender, genName, genInt)((r, name, a) => holds(Render.laws.labelEach(r, name, a)))
  }
  property("R8 a label and a contramap commute") {
    Prop.forAll(genRender, genName, genFunction, genInt) { (r, name, f, b) =>
      holds(Render.laws.labelContramap(r, name, f, b))
    }
  }

  // ── Examples ──

  test("Example: an empty part leaves no separator, and the outline finds each part in the text") {
    val goal: Option[String] = None
    val task                 = Doc.text("The folder of the session: /tmp/x.").label("folder") ++
      Render.option(Render.text).render(goal).label("goal") ++
      (Doc.text("rule one") +/ Doc.text("rule two")).label("shell")
    assertEquals(task.layout, "The folder of the session: /tmp/x.\n\nrule one\nrule two")
    assertEquals(task.outline.map(_.path), Vector(Vector("folder"), Vector("shell")))
    val shell = task.outline(1)
    assertEquals(task.layout.substring(shell.start, shell.end), "rule one\nrule two")
  }
