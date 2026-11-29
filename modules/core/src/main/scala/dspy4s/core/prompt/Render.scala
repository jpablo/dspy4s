package dspy4s.core.prompt

import dspy4s.algebra.{<->, IsEq, Law, Monoid}

/** How a value of `A` shows in a prompt (docs/signatures/PROMPT_FORMS.md, 5): a function from `A` to a [[Doc]].
  *
  * The type is the function itself, so each law of the design is a fact about functions. A render composes: `contramap`
  * moves it to another type, `join` puts two renders of one type together point by point, and `either` chooses between
  * two renders. A render for a case class comes from the renders of its fields, with `contramap` and `++`. Two renders
  * are equal when they give equal documents for each value.
  */
opaque type Render[-A] = A => Doc

object Render:

  /** The render that gives `f(a)` for a value `a`. */
  def apply[A](f: A => Doc): Render[A] = f

  /** A text as it is, with no label. */
  val text: Render[String] = Doc.text

  /** The render that shows nothing. It is the identity of each join. */
  val empty: Render[Any] = _ => Doc.empty

  /** The renders `renders` point by point: for a value, their documents joined with `sep` ([[Doc.join]]). */
  def join[A](sep: String)(renders: Render[A]*): Render[A] = a => Doc.join(sep)(renders.map(_(a))*)

  /** `left` for a `Left`, and `right` for a `Right`. */
  def either[A, B](left: Render[A], right: Render[B]): Render[Either[A, B]] = _.fold(left, right)

  /** Nothing for `None`, and `r` for the value of a `Some`. */
  def option[A](r: Render[A]): Render[Option[A]] = either(empty, r).contramap[Option[A]](_.toRight(()))

  /** The documents of the items, joined with `sep`. */
  def each[A](sep: String)(r: Render[A]): Render[Vector[A]] = items => Doc.join(sep)(items.map(r)*)

  /** The monoid of the renders of `A` under the join with `sep`, point by point. */
  def monoid[A](sep: String): Monoid[Render[A]] =
    new Monoid[Render[A]]:
      def empty: Render[A]                                                = Render.empty
      extension (a: Render[A]) infix def combine(b: Render[A]): Render[A] = join(sep)(a, b)

  extension [A](r: Render[A])

    /** The document of `a`. */
    def render(a: A): Doc = r(a)

    /** This render for a `B`, through `f`. */
    def contramap[B](f: B => A): Render[B] = f.andThen(r)

    /** This render with the label `name` on the document of each value. */
    def label(name: String): Render[A] = a => Doc.label(name, r(a))

    /** This render and `other` as two blocks. */
    def ++(other: Render[A]): Render[A] = join(Doc.Blank)(r, other)

    /** This render and `other` as lines. */
    def +/(other: Render[A]): Render[A] = join(Doc.Line)(r, other)

    /** This render for the first value of a pair, and `other` for the second one, as two blocks. */
    def zip[B](other: Render[B]): Render[(A, B)] =
      join(Doc.Blank)(r.contramap[(A, B)](_._1), other.contramap[(A, B)](_._2))

  /** The laws of a render (docs/signatures/PROMPT_FORMS.md, 5.2), each at one value. R3, the monoid of each join, comes
    * from [[dspy4s.algebra.Monoid]] through [[monoid]].
    */
  private[dspy4s] object laws:

    @Law("R1 contramap of the identity is the same render")
    def contramapIdentity[A](r: Render[A], a: A): IsEq[Doc] = r.contramap(identity[A]).render(a) <-> r.render(a)

    @Law("R2 two contramaps are one contramap of the composition")
    def contramapComposition[A, B, C](r: Render[A], f: B => A, g: C => B, c: C): IsEq[Doc] =
      r.contramap(f).contramap(g).render(c) <-> r.contramap(f.compose(g)).render(c)

    @Law("R3b a join of renders is the join of their documents")
    def joinPointwise[A](sep: String, r1: Render[A], r2: Render[A], a: A): IsEq[Doc] =
      join(sep)(r1, r2).render(a) <-> Doc.join(sep)(r1.render(a), r2.render(a))

    @Law("R4a either shows a Left with the left render")
    def eitherLeft[A, B](left: Render[A], right: Render[B], a: A): IsEq[Doc] =
      either(left, right).render(Left(a)) <-> left.render(a)

    @Law("R4b either shows a Right with the right render")
    def eitherRight[A, B](left: Render[A], right: Render[B], b: B): IsEq[Doc] =
      either(left, right).render(Right(b)) <-> right.render(b)

    @Law("R5a option shows nothing for None")
    def optionNone[A](r: Render[A]): IsEq[Doc] = option(r).render(None) <-> Doc.empty

    @Law("R5b option shows the value of a Some with the render")
    def optionSome[A](r: Render[A], a: A): IsEq[Doc] = option(r).render(Some(a)) <-> r.render(a)

    @Law("R6a each shows nothing for no item")
    def eachEmpty[A](sep: String, r: Render[A]): IsEq[Doc] = each(sep)(r).render(Vector.empty) <-> Doc.empty

    @Law("R6b each of two vectors is the join of each of them: a monoid homomorphism from Vector")
    def eachConcat[A](sep: String, r: Render[A], xs: Vector[A], ys: Vector[A]): IsEq[Doc] =
      each(sep)(r).render(xs ++ ys) <-> Doc.join(sep)(each(sep)(r).render(xs), each(sep)(r).render(ys))

    @Law("R3c zip shows the two values of a pair as two blocks")
    def zipPair[A, B](ra: Render[A], rb: Render[B], a: A, b: B): IsEq[Doc] =
      ra.zip(rb).render((a, b)) <-> (ra.render(a) ++ rb.render(b))

    @Law("R9 the label of a render is the label of each of its documents")
    def labelEach[A](r: Render[A], name: String, a: A): IsEq[Doc] =
      r.label(name).render(a) <-> Doc.label(name, r.render(a))

    @Law("R8 a label and a contramap commute")
    def labelContramap[A, B](r: Render[A], name: String, f: B => A, b: B): IsEq[Doc] =
      r.label(name).contramap(f).render(b) <-> r.contramap(f).label(name).render(b)
