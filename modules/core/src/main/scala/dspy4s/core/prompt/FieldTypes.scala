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

  private final case class Plain[A](
      name       : String,
      description: Option[String],
      render     : Render[A],
      read       : Read[A],
      note       : Option[String]
  ) extends OutputType[A]
