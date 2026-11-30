package dspy4s.core.prompt

/** Source code in the language `L`, as one text (docs/signatures/PROMPT_FORMS.md, 7.7). It is the port of upstream
  * `dspy.Code`, with the language in the type, for example `Code["scala"]`.
  *
  * The render shows the text in one fence of the language. The read takes the body of the first fence of the language,
  * in any case (```` ```Scala ````), else of the first fence with no language, else the whole text when the text has no
  * fence line (docs/signatures/PROMPT_FORMS.md, 7.9, C1). A text with only fence lines is the empty code. A text with
  * only fences of other languages fails, because the render of such a text would make another fence, and the read of
  * the history would not give the value again (F1). The read finds the fences as Markdown does ([[Read.fenceWhere]]).
  */
final case class Code[L <: String & Singleton](text: String) derives CanEqual

object Code:

  /** The output type of `Code[L]`, with the language from the type. */
  given outputType[L <: String & Singleton](using language: ValueOf[L]): OutputType[Code[L]] =
    val name = language.value
    OutputType(
      name = "Code",
      description = Some(s"Source code in $name."),
      render = Render.text.contramap[Code[L]](code => s"```$name\n${code.text}\n```"),
      read = Read.fenceWhere(s"```$name")(_.equalsIgnoreCase(name)).orElse(Read.fence(""))
        .orElse(Read.text.emap(plain)).map(Code[L](_)),
      note = Some(s"the source code in one ```$name fence")
    )

  /** `text` with each line end as `\n`, when no line of it starts with ```. The body of a fence has its lines joined
    * with `\n`, so a text with another line end would not read the same after its render (F1). A text with no line of
    * code, only fence lines and empty lines (for example a lone ```), is the empty code: a model writes such a text for
    * a fence with no code (docs/signatures/PROMPT_FORMS.md, 7.9). Each other text with a fence line is an error.
    */
  private def plain(text: String): Either[ReadError, String] =
    val lines = text.linesIterator.toVector
    if lines.forall(line => line.isBlank || line.strip.startsWith("```")) then Right("")
    else if lines.exists(_.strip.startsWith("```")) then
      Left(ReadError("the text has a fence line, but no fence of the language"))
    else Right(lines.mkString("\n"))
