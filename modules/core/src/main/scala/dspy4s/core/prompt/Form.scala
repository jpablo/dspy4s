package dspy4s.core.prompt

import dspy4s.algebra.{<->, IsEq, Law}

/** A render and a read of one type (docs/signatures/PROMPT_FORMS.md, 6): the form of an output field. The demos and the
  * history show an output with the render, and the reply gives it back through the read.
  *
  * A form has no product: the read of two values in one text cannot find the edge between them (decision of round 1).
  * It composes through `imap`, and through the `orElse` of its read.
  */
final case class Form[A](render: Render[A], read: Read[A]):

  /** This form for a `B`: `f` after the read, and `g` before the render. The round trip F1 stays when `f(g(b)) == b`
    * for each `b` (F2).
    */
  def imap[B](f: A => B, g: B => A): Form[B] = Form(render.contramap(g), read.map(f))

object Form:

  /** The laws of a form (docs/signatures/PROMPT_FORMS.md, 6.2), each at one text of a reply. */
  private[dspy4s] object laws:

    /** The read of the shown value of a read value gives that value again. A reply gives only the values that the read
      * gives, so the law holds on those values, and a value of the history reads the same as in its reply.
      */
    @Law("F1 the round trip on the values that the read gives")
    def roundTrip[A](form: Form[A], s: String): IsEq[Either[Vector[ReadError], A]] =
      form.read.read(s).flatMap(a => form.read.read(form.render.render(a).layout)) <-> form.read.read(s)

    /** F1 for `form.imap(f, g)`. It holds when F1 holds for `form` and `f(g(b)) == b` for each `b`. */
    @Law("F2 imap keeps the round trip")
    def imapRoundTrip[A, B](form: Form[A], f: A => B, g: B => A, s: String): IsEq[Either[Vector[ReadError], B]] =
      roundTrip(form.imap(f, g), s)
