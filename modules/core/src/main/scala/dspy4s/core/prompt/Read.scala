package dspy4s.core.prompt

import dspy4s.algebra.{<->, IsEq, Law, Monoid}

/** Why a text is not a value of a type: the error of a read (docs/signatures/PROMPT_FORMS.md, 6). */
final case class ReadError(message: String) derives CanEqual

/** How a value of `A` comes from the text of a reply (docs/signatures/PROMPT_FORMS.md, 6): a function from the text to
  * the value, or to the errors of the read.
  *
  * The type is the function itself, so each law of the design is a fact about functions. A read composes: `map` and
  * `emap` change its value, and `orElse` tries a second read when the first one fails. A read has no product: it cannot
  * split a text back into two parts (decision of round 1). Two reads are equal when they give equal results for each
  * text.
  */
opaque type Read[+A] = String => Either[Vector[ReadError], A]

object Read:

  /** The read that gives `f(text)` for a text. */
  def apply[A](f: String => Either[Vector[ReadError], A]): Read[A] = f

  /** The text with no white space at its two ends. */
  val text: Read[String] = s => Right(s.strip)

  /** The body of the first fence of `language`, with no white space at its two ends. A fence starts with a line that is ``` and `language`, and it ends at the next line that is ```.
    * Each line can have white space at its two ends. A text with no such fence fails. The `language` "" reads a fence
    * with no language.
    */
  def fence(language: String): Read[String] =
    s =>
      val lines = s.linesIterator.toVector
      val open  = lines.indexWhere(_.strip == s"```$language")
      val close = if open < 0 then -1 else lines.indexWhere(_.strip == "```", open + 1)
      if close < 0 then Left(Vector(ReadError(s"the text has no ```$language fence")))
      else Right(lines.slice(open + 1, close).mkString("\n").strip)

  /** The read that fails with no error. It is the identity of `orElse`. */
  val never: Read[Nothing] = _ => Left(Vector.empty)

  /** The read that fails with the error `message`. */
  def fail(message: String): Read[Nothing] = _ => Left(Vector(ReadError(message)))

  /** The monoid of the reads of `A` under `orElse`, with the identity [[never]]. */
  def monoid[A]: Monoid[Read[A]] =
    new Monoid[Read[A]]:
      def empty: Read[A]                                            = never
      extension (a: Read[A]) infix def combine(b: Read[A]): Read[A] = a.orElse(b)

  extension [A](r: Read[A])

    /** The value of `text`, or the errors of the read. */
    def read(text: String): Either[Vector[ReadError], A] = r(text)

    /** This read with `f` on its value. */
    def map[B](f: A => B): Read[B] = s => r(s).map(f)

    /** This read with `f` on its value, which can fail. */
    def emap[B](f: A => Either[ReadError, B]): Read[B] = s => r(s).flatMap(a => f(a).left.map(Vector(_)))

    /** This read, and `other` when this read fails. A failure of the two has the errors of this read, then the errors
      * of `other`.
      */
    def orElse[B >: A](other: Read[B]): Read[B] =
      s =>
        r(s) match
          case Left(first) => other(s).left.map(first ++ _)
          case found       => found

  /** The laws of a read (docs/signatures/PROMPT_FORMS.md, 6.2), each at one text. Q2, the monoid of `orElse`, comes
    * from [[dspy4s.algebra.Monoid]] through [[monoid]].
    */
  private[dspy4s] object laws:

    @Law("Q1a map of the identity is the same read")
    def mapIdentity[A](r: Read[A], s: String): IsEq[Either[Vector[ReadError], A]] =
      r.map(identity[A]).read(s) <-> r.read(s)

    @Law("Q1b two maps are one map of the composition")
    def mapComposition[A, B, C](r: Read[A], f: A => B, g: B => C, s: String): IsEq[Either[Vector[ReadError], C]] =
      r.map(f).map(g).read(s) <-> r.map(g.compose(f)).read(s)

    @Law("Q2b a failure of orElse has the errors of the two reads, in their order")
    def orElseErrors(a: String, b: String, s: String): IsEq[Either[Vector[ReadError], Nothing]] =
      fail(a).orElse(fail(b)).read(s) <-> Left(Vector(ReadError(a), ReadError(b)))

    /** The law holds when `before` has no fence line of `language`, and `body` has no line that is ```. */
    @Law("Q3 a fence of the language gives its body with no white space at its two ends")
    def fenceBody(
        language: String,
        before  : String,
        body    : String,
        after   : String
    ): IsEq[Either[Vector[ReadError], String]] =
      fence(language).read(s"$before\n```$language\n$body\n```\n$after") <-> Right(body.strip)

    @Law("Q4 the text read is the text with no white space at its two ends")
    def textStrip(s: String): IsEq[Either[Vector[ReadError], String]] = text.read(s) <-> Right(s.strip)
