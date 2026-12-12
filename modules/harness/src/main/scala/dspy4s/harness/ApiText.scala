package dspy4s.harness

import dspy4s.core.prompt.{Doc, InputType, Render}
import dspy4s.harness.guest.Mode
import dspy4s.harness.repl.ApiReference

/** The API reference of a session as a typed value (CODE_HARNESS_DESIGN.md, 5.1, and docs/signatures/PROMPT_FORMS.md,
  * 7.8, step 3): the header, and the kept files of the source of the guest API for the mode of the session
  * (`ApiReference.parts`).
  *
  * The policy input holds this value, so a trace keeps its structure (7.2). Its form gives the text of the reference
  * before round 5, with a label for each file and for each definition with a name. A definition in the body of another
  * one has the label of that one too, for example `Guest.scala` / `api` / `read`. So the record of a policy call holds
  * each call of the reference with its place.
  */
final case class ApiText(header: String, files: Vector[ApiReference.File]) derives CanEqual

object ApiText:

  /** The two comment lines before the reference. */
  val Header: String = "// The guest API. A cell is Scala 3 with capture checking and safe mode.\n" +
    "// The reference shows only the calls that the mode of this session gives."

  /** The API reference for a cell of `mode`: the header, and the kept files of the source of the guest API. */
  def of(mode: Mode, hostExec: Boolean = false): ApiText = ApiText(Header, ApiReference.parts(mode, hostExec))

  /** The text and the outline of a reference: the header, then each file with its label, with a blank line between two
    * parts. The text of the files is `ApiReference(mode)`.
    */
  val render: Render[ApiText] = Render { api =>
    Doc.text(api.header) ++ Doc.join(Doc.Blank)(api.files.map(file => items(file.items)._2.label(file.name))*)
  }

  /** The form of a reference in the prompt: its text, as a `String` field shows a text (PROMPT_FORMS.md, 7.8, R3). */
  given InputType[ApiText] = InputType.text(render)

  /** The Doc of the kept items `kept`, and true when they start with a blank line. A blank line between two definitions
    * makes the separator of the two a blank line.
    */
  private def items(kept: Vector[ApiReference.Item]): (Boolean, Doc) =
    val doc = kept.foldLeft((Doc.empty, false)) {
      case ((done, _), ApiReference.Item.Blank)                   => (done, true)
      case ((done, blank), defined: ApiReference.Item.Definition) =>
        (Doc.join(if blank then Doc.Blank else Doc.Line)(done, definition(defined)), false)
    }._1
    (kept.headOption.contains(ApiReference.Item.Blank), doc)

  /** The Doc of a definition: its comments and its code, its body, and its end, with the label of its name. */
  private def definition(defined: ApiReference.Item.Definition): Doc =
    val head          = Doc.text((defined.comments ++ defined.code).mkString("\n"))
    val (blank, body) = items(defined.body)
    val whole         = Doc.join(Doc.Line)(
      Doc.join(if blank then Doc.Blank else Doc.Line)(head, body),
      Doc.text(defined.end.mkString("\n"))
    )
    defined.name.fold(whole)(whole.label)
