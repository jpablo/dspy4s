package dspy4s.core.prompt

/** Source code in the language `L`, as one text (docs/signatures/PROMPT_FORMS.md, 7.7). It is the port of upstream
  * `dspy.Code`, with the language in the type, for example `Code["scala"]`.
  *
  * The render shows the text in one fence of the language. The read takes the body of the first fence of the language,
  * else the whole text when the text has no fence line. A text with a fence line of another kind fails, because the
  * render of such a text would make another fence, and the read of the history would not give the value again (F1).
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
      read = Read.fence(name).orElse(Read.text.emap(plain)).map(Code[L](_)),
      note = Some(s"the source code in one ```$name fence")
    )

  /** `text` with each line end as `\n`, when no line of it starts with ```, else an error. The body of a fence has its
    * lines joined with `\n`, so a text with another line end would not read the same after its render (F1).
    */
  private def plain(text: String): Either[ReadError, String] =
    val lines = text.linesIterator.toVector
    if lines.exists(_.strip.startsWith("```")) then
      Left(ReadError("the text has a fence line, but no fence of the language"))
    else Right(lines.mkString("\n"))
