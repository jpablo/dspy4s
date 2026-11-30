package dspy4s.core.prompt

import dspy4s.core.contracts.TypeRef

/** The prompt form of a type in an input field (docs/signatures/PROMPT_FORMS.md, 7.1): the name of the type in the
  * field list, the line of its description, and its render.
  *
  * The name and the description belong to the type, not to the render. If `Render` held a name, `contramap` would give
  * a render of another type with the name of the first one.
  */
trait InputType[A]:

  /** The name of the type in the field list, for example `Code`. */
  def name: String

  /** The text of the line `Type description of <name>: <description>` in the field list, or none. */
  def description: Option[String]

  /** How a value of the type shows in a prompt. */
  def render: Render[A]

object InputType:

  /** The input type with `name`, `description` and `render`. */
  def apply[A](name: String, description: Option[String], render: Render[A]): InputType[A] =
    Plain(name, description, render)

  /** The input type of a value that the model reads as plain text (docs/signatures/PROMPT_FORMS.md, 7.8): the type name
    * of a `String` field, and no description. So a field with this form has the field list and the request of a
    * `String` field with the same text (V10), and only the outline of the text has its parts. The task of the policy of
    * the harness has this form.
    */
  def text[A](render: Render[A]): InputType[A] = Plain(TypeRef.string.repr, None, render)

  /** The input type of an optional value (docs/signatures/PROMPT_FORMS.md, 7.9): the name and the description of `t`,
    * and no text for no value ([[Render.option]]).
    */
  def option[A](t: InputType[A]): InputType[Option[A]] = Plain(t.name, t.description, Render.option(t.render))

  /** The input type of `Option[A]` for each `A` with an input type. The search for an `InputType[Option[A]]` does not
    * see the companion of `OutputType`, so this given is the one form of an optional input (R6.5).
    */
  given optionType[A](using t: InputType[A]): InputType[Option[A]] = option(t)

  private final case class Plain[A](name: String, description: Option[String], render: Render[A]) extends InputType[A]

/** The prompt form of a type in an output field (docs/signatures/PROMPT_FORMS.md, 7.1): an input type with a read and
  * the note of its placeholder. An output needs a render too, because the demos and the history show it.
  */
trait OutputType[A] extends InputType[A]:

  /** How a value of the type comes from the text of a reply. */
  def read: Read[A]

  /** The text of the note of the placeholder of the field in the structure, or none. */
  def note: Option[String]

  /** The render and the read of the type. */
  final def form: Form[A] = Form(render, read)

object OutputType:

  /** The output type with `name`, `description`, `render`, `read` and `note`. */
  def apply[A](
      name       : String,
      description: Option[String],
      render     : Render[A],
      read       : Read[A],
      note       : Option[String]
  ): OutputType[A] = Plain(name, description, render, read, note)

  /** The output type of an optional value (docs/signatures/PROMPT_FORMS.md, 7.9, C2): the name and the description of
    * `t`. The render of no value is the empty text, and the render of `Some(a)` is the render of `a`. The read of a
    * null text (empty, `null`, `none` or `n/a`, in any case) is no value, and the read of each other text is `Some` of
    * the read of `t` ([[Read.option]]). The note is the note of `t` with ", or empty for no value". The round trip F1
    * holds when it holds for `t` and the render of no read value of `t` is a null text.
    */
  def option[A](t: OutputType[A]): OutputType[Option[A]] =
    Plain(
      t.name,
      t.description,
      Render.option(t.render),
      Read.option(t.read),
      t.note.map(n => s"$n, or empty for no value")
    )

  /** The output type of `Option[A]` for each `A` with an output type. */
  given optionType[A](using t: OutputType[A]): OutputType[Option[A]] = option(t)

  private final case class Plain[A](
      name       : String,
      description: Option[String],
      render     : Render[A],
      read       : Read[A],
      note       : Option[String]
  ) extends OutputType[A]
