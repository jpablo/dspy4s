package dspy4s.core.prompt

import dspy4s.algebra.{<->, IsEq, Law, Monoid}

/** A labeled part of the text of a [[Doc]]: the characters from `start` up to `end` of [[Doc.layout]], and the labels
  * of the part, from the outermost label to the innermost one.
  */
final case class Span(start: Int, end: Int, path: Vector[String]) derives CanEqual:

  /** This span, `by` characters later in the text. */
  def shift(by: Int): Span = Span(start + by, end + by, path)

/** The content of a prompt (docs/signatures/PROMPT_FORMS.md, 4): a text, and the labeled parts of that text.
  *
  *   - [[layout]] is the text that the model reads.
  *   - [[outline]] is the labeled parts, for a tool that shows the prompt. A label does not change the text, so the
  *     tool finds each part with no parse of the text.
  *
  * Two values are equal when their layouts and their outlines are equal. No other observation exists. The constructor
  * is private, so each value comes from [[Doc.empty]], [[Doc.text]], [[Doc.join]] and [[Doc.label]], and each value is
  * well formed ([[Doc.wellFormed]]). The outline lists the spans in the order of their starts, and an outer span comes
  * before the spans in it.
  */
final case class Doc private (layout: String, outline: Vector[Span]) derives CanEqual:

  def isEmpty: Boolean  = layout.isEmpty
  def nonEmpty: Boolean = !isEmpty

  /** This document and `other` as two blocks, with a blank line between them. */
  def ++(other: Doc): Doc = Doc.join(Doc.Blank)(this, other)

  /** This document and `other` as lines, with one line end between them. */
  def +/(other: Doc): Doc = Doc.join(Doc.Line)(this, other)

  /** This document with the label `name`. */
  def label(name: String): Doc = Doc.label(name, this)

object Doc:

  /** The separator of two blocks: a blank line. */
  val Blank: String = "\n\n"

  /** The separator of two lines. */
  val Line: String = "\n"

  /** The document with no text. Each join keeps the other side as it is. */
  val empty: Doc = new Doc("", Vector.empty)

  /** The text `s` with no label. The empty text is [[empty]]. */
  def text(s: String): Doc = if s.isEmpty then empty else new Doc(s, Vector.empty)

  /** `d` with the label `name` on its whole text. An empty document stays empty, because it has no text to label. */
  def label(name: String, d: Doc): Doc =
    if d.isEmpty then empty
    else new Doc(d.layout, Span(0, d.layout.length, Vector(name)) +: d.outline.map(s => s.copy(path = name +: s.path)))

  /** The documents `docs` in their order, with `sep` between two documents that are not empty. An empty document leaves
    * no separator. For each `sep`, the join of two documents is a monoid with the identity [[empty]] ([[monoid]]).
    */
  def join(sep: String)(docs: Doc*): Doc = docs.foldLeft(empty)(joinTwo(sep))

  /** The monoid of the join with `sep`. */
  def monoid(sep: String): Monoid[Doc] =
    new Monoid[Doc]:
      def empty: Doc                                    = Doc.empty
      extension (a: Doc) infix def combine(b: Doc): Doc = joinTwo(sep)(a, b)

  /** The join of two documents with `sep`. The spans of `b` move by the length of the text before `b`. */
  private def joinTwo(sep: String)(a: Doc, b: Doc): Doc =
    if a.isEmpty then b
    else if b.isEmpty then a
    else
      val offset = a.layout.length + sep.length
      new Doc(a.layout + sep + b.layout, a.outline ++ b.outline.map(_.shift(offset)))

  /** True when each span of `d` has a label, is in the text and is not empty, and each span with more than one label is
    * in a span with the labels of its path less the last one. Each value of [[Doc]] is well formed.
    */
  def wellFormed(d: Doc): Boolean =
    d.outline.forall { s =>
      s.path.nonEmpty && 0 <= s.start && s.start < s.end && s.end <= d.layout.length &&
      (s.path.size == 1 ||
        d.outline.exists(p => p.path == s.path.init && p.start <= s.start && s.end <= p.end))
    }

  /** The laws of a document (docs/signatures/PROMPT_FORMS.md, 4.2). D2, the monoid of each join, comes from
    * [[dspy4s.algebra.Monoid]] through [[monoid]].
    */
  private[dspy4s] object laws:

    @Law("D1 the empty text is the empty document")
    def emptyText: IsEq[Doc] = text("") <-> empty

    @Law("D3 the text of a join is the texts with the separator between those that are not empty")
    def joinText(sep: String, x: String, y: String): IsEq[String] =
      join(sep)(text(x), text(y)).layout <-> Vector(x, y).filter(_.nonEmpty).mkString(sep)

    @Law("D4 a label does not change the text")
    def labelKeepsText(name: String, d: Doc): IsEq[String] = label(name, d).layout <-> d.layout

    @Law("D5 the label of the empty document is the empty document")
    def labelEmpty(name: String): IsEq[Doc] = label(name, empty) <-> empty

    @Law("D6 a label adds one span on the whole text, and its name at the start of each path in it")
    def labelOutline(name: String, d: Doc): IsEq[Vector[Span]] =
      label(name, d).outline <->
        (if d.isEmpty then Vector.empty
         else Span(0, d.layout.length, Vector(name)) +: d.outline.map(s => Span(s.start, s.end, name +: s.path)))

    @Law("D7 a join keeps the spans of each side, and moves those of the right side after the left text")
    def joinOutline(sep: String, a: Doc, b: Doc): IsEq[Vector[Span]] =
      join(sep)(a, b).outline <->
        (a.outline ++ b.outline.map(_.shift(if a.isEmpty then 0 else a.layout.length + sep.length)))

    @Law("D8 in each context, the span of a label covers the text of its part")
    def spanCoversPart(sep: String, before: Doc, name: String, d: Doc, after: Doc): IsEq[Option[String]] =
      val whole = join(sep)(before, label(name, d), after)
      val found = Option.when(d.nonEmpty)(whole.outline(before.outline.size))
      found.map(s => whole.layout.substring(s.start, s.end)) <-> Option.when(d.nonEmpty)(d.layout)

    @Law("D9 each document is well formed")
    def isWellFormed(d: Doc): IsEq[Boolean] = wellFormed(d) <-> true
