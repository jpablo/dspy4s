package dspy4s.core.prompt

import dspy4s.algebra.{<->, IsEq, Law, Monoid}
import dspy4s.core.collections.Traverse
import dspy4s.core.contracts.{DspyError, DynamicValues, ValidationError}
import zio.blocks.schema.DynamicValue

/** The form of one field at the level of the record (docs/signatures/PROMPT_FORMS.md, 7.3): the bridge between a typed
  * `InputType` or `OutputType` and the records of dspy4s.
  *
  *   - `show` decodes the structural value of the field, then renders it.
  *   - `read`, only for an output field, reads the text of a reply, then encodes the value as the record holds it.
  *
  * The constructors take the codec of the field in the record as two functions, so the form and the record agree on the
  * structural value. The derivation of a signature gives the codec of its shape.
  */
final case class FieldForm(
    name       : String,
    description: Option[String],
    show       : DynamicValue => Either[DspyError, Doc],
    read       : Option[String => Either[Vector[ReadError], DynamicValue]],
    note       : Option[String]
) derives CanEqual

object FieldForm:

  /** The form of an input field of type `A`, with `decode` from the structural value of the field. */
  def input[A](t: InputType[A])(decode: DynamicValue => Either[DspyError, A]): FieldForm =
    FieldForm(t.name, t.description, value => decode(value).map(t.render.render), None, None)

  /** The form of an output field of type `A`, with `decode` from the structural value and `encode` to it. */
  def output[A](t: OutputType[A])(decode: DynamicValue => Either[DspyError, A], encode: A => DynamicValue): FieldForm =
    FieldForm(
      t.name,
      t.description,
      value => decode(value).map(t.render.render),
      Some(text => t.read.read(text).map(encode)),
      t.note
    )

/** The forms of the fields of a signature, by the name of the field (docs/signatures/PROMPT_FORMS.md, 7.3). The prompt
  * is a view of the record: `show` gives the text of each formed field for a request, and `read` gives the structural
  * value of each formed output of a reply. A field with no form stays as it is, so the empty view changes nothing.
  */
final case class PromptView(forms: Map[String, FieldForm]) derives CanEqual:

  def isEmpty: Boolean = forms.isEmpty

  /** The Doc of each formed field of `values` that has a value, in the order of the record
    * (docs/signatures/PROMPT_FORMS.md, 7.8). A null value has no Doc, because it is the value of an absent optional
    * field. A value that the form cannot decode is an error. The harness records the parts of its prompt from these
    * Docs, so the record and the request come from one function (V9).
    */
  def docs(values: DynamicValue.Record): Either[DspyError, Vector[(String, Doc)]] =
    val formed = DynamicValues.recordEntries(values).flatMap { (name, value) =>
      forms.get(name).filterNot(_ => PromptView.isNull(value)).map(form => (name, form, value))
    }
    Traverse.either(formed) { (name, form, value) =>
      form.show(value).left.map(e => ValidationError(s"The field $name: ${e.message}")).map(name -> _)
    }

  /** `values` with the text of each formed field as a `String` value: the layout of its Doc ([[docs]], V9). A null
    * value stays, because it is the value of an absent optional field. A value that the form cannot decode is an error.
    */
  def show(values: DynamicValue.Record): Either[DspyError, DynamicValue.Record] =
    docs(values).map { shown =>
      val texts = shown.toMap
      DynamicValues.recordFromEntries(DynamicValues.recordEntries(values).map { (name, value) =>
        name -> texts.get(name).fold(value)(doc => DynamicValues.string(doc.layout))
      })
    }

  /** `values` with the structural value of each formed output that has a text. A field with no read, and a null value,
    * stay as they are. A failed read is an error with the errors of the read.
    */
  def read(values: DynamicValue.Record): Either[DspyError, DynamicValue.Record] =
    Traverse.either(DynamicValues.recordEntries(values)) { (name, value) =>
      (forms.get(name).flatMap(_.read), DynamicValues.asString(value)) match
        case (Some(read), Some(text)) => read(text).left.map(errors =>
            ValidationError(s"The field $name: ${errors.map(_.message).mkString("; ")}")
          ).map(name -> _)
        case (Some(_), None) if !PromptView.isNull(value) =>
          Left(ValidationError(s"The field $name has no text to read."))
        case _ => Right(name -> value)
    }.map(DynamicValues.recordFromEntries)

  /** The forms of this view and of `other`. For a name in both, this view wins. */
  def ++(other: PromptView): PromptView = PromptView(other.forms ++ forms)

object PromptView:

  /** True for the null value of an absent optional field. */
  private def isNull(value: DynamicValue): Boolean =
    value match
      case _: DynamicValue.Null.type => true
      case _                         => false

  /** The view with no form. It changes nothing. */
  val empty: PromptView = PromptView(Map.empty)

  /** The monoid of the views under `++`, with the identity [[empty]] (V0). */
  val monoid: Monoid[PromptView] = new Monoid[PromptView]:
    def empty: PromptView                                                  = PromptView.empty
    extension (a: PromptView) infix def combine(b: PromptView): PromptView = a ++ b

  /** The laws of a view (docs/signatures/PROMPT_FORMS.md, 7.6). V0, the monoid, comes from [[dspy4s.algebra.Monoid]]
    * through [[monoid]]. V4 to V8 are laws of the adapter and of the signature, so they come with them.
    */
  private[dspy4s] object laws:

    @Law("V0b for a name in two views, the left view wins")
    def leftWins(a: PromptView, b: PromptView, name: String): IsEq[Option[FieldForm]] = (a ++ b).forms.get(name) <->
      a.forms.get(name).orElse(b.forms.get(name))

    /** The law holds when `decode(encode(a)) == Right(a)`. */
    @Law("V1 the text of a formed input field is the layout of the render of its value")
    def showRender[A](
        t     : InputType[A],
        decode: DynamicValue => Either[DspyError, A],
        encode: A => DynamicValue,
        name  : String,
        a     : A,
        rest  : DynamicValue.Record
    ): IsEq[Option[DynamicValue]] =
      val view   = PromptView(Map(name -> FieldForm.input(t)(decode)))
      val values = DynamicValues.recordFromEntries(DynamicValues.recordEntries(rest).filterNot(_._1 == name) :+
        (name -> encode(a)))
      view.show(values).toOption.flatMap(DynamicValues.recordGet(_, name)) <->
        Some(DynamicValues.string(t.render.render(a).layout))

    /** The law holds when `decode(encode(a)) == Right(a)`. */
    @Law("V2 the decode of a read output is the read of its type")
    def readDecode[A](
        t     : OutputType[A],
        decode: DynamicValue => Either[DspyError, A],
        encode: A => DynamicValue,
        name  : String,
        text  : String
    ): IsEq[Option[A]] =
      val view = PromptView(Map(name -> FieldForm.output(t)(decode, encode)))
      view.read(DynamicValues.recordFromEntries(Vector(name -> DynamicValues.string(text))))
        .toOption.flatMap(DynamicValues.recordGet(_, name)).flatMap(decode(_).toOption) <->
        t.read.read(text).toOption

    @Law("V9 show is the layout of docs, and no other field changes")
    def showDocs(view: PromptView, values: DynamicValue.Record): IsEq[Either[DspyError, DynamicValue.Record]] =
      view.show(values) <-> view.docs(values).map { docs =>
        DynamicValues.recordFromEntries(DynamicValues.recordEntries(values).map { (name, value) =>
          name -> docs.collectFirst { case (`name`, doc) => DynamicValues.string(doc.layout) }.getOrElse(value)
        })
      }

    /** The law holds when each formed field of `values` with a value decodes. */
    @Law("V9b docs has one Doc for each formed field with a value, in the order of the record")
    def docsNames(view: PromptView, values: DynamicValue.Record): IsEq[Either[DspyError, Vector[String]]] =
      view.docs(values).map(_.map(_._1)) <-> Right(DynamicValues.recordEntries(values).collect {
        case (name, value) if view.forms.contains(name) && !isNull(value) => name
      })

    /** The law holds for a record of the outputs of a reply: each formed field of `values` has a read. */
    @Law("V3 F1 through the view: the read of the shown value of a read record gives that record again")
    def viewRoundTrip(view: PromptView, values: DynamicValue.Record): IsEq[Either[DspyError, DynamicValue.Record]] =
      view.read(values).flatMap(r => view.show(r).flatMap(view.read)) <-> view.read(values)
