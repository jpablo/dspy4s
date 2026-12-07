package dspy4s.harness

import dspy4s.core.prompt.{Doc, InputType, Render}

/** The task of the policy in a program call (docs/signatures/PROMPT_FORMS.md, 7.8): the head, the input fields with the
  * cut text of each value, and the source of the preamble, if any. The head is the instructions of the signature, or
  * the task of a child of `rlm`. `SessionTree.programTask` makes it.
  *
  * The policy input holds this value, so a trace keeps its structure (7.2). Its form gives its text in the prompt, the
  * text that `Harness.task` gave before round 5, with a label for each part.
  */
final case class ProgramTask(head: String, inputs: Vector[ProgramTask.Input], preamble: Option[String])
    derives CanEqual

object ProgramTask:

  /** One input field of the task: its name, and the text of its value, cut to `SessionTree.InputLimit` characters. */
  final case class Input(name: String, value: String) derives CanEqual

  /** The line before the input fields. */
  private val InputsHead = "The input fields, each also a val of the preamble:"

  /** The text of a task with no input fields. */
  private val NoInputs = "The task has no input fields."

  /** The last line of each task. */
  private val Submit = "Give the result with submit."

  /** The input fields, one line each with the label of its name, or the text of a task with no input fields. */
  private val inputs: Render[Vector[Input]] = Render { fields =>
    if fields.isEmpty then Doc.text(NoInputs)
    else
      Doc.text(InputsHead) +/
        Render.each(Doc.Line)(Render[Input](field => Doc.text(s"- ${field.name}: ${field.value}").label(field.name)))
          .render(fields)
  }

  /** The source of the preamble in a fence, so the model sees the types of `submit` and of the input vals (5.1). */
  private val preamble: Render[String] = Render.text.contramap[String](source =>
    s"The preamble of the REPL defines these names:\n```scala\n${source.trim}\n```"
  )

  /** The text and the outline of a task: the head, the input fields, the preamble and the line about `submit`, with a
    * blank line between two parts, and the labels `head`, `inputs` (with one label for each field), `preamble` and
    * `submit`. An empty head leaves no part, so its text has no blank lines at its start.
    */
  val render: Render[ProgramTask] = Render.text.contramap[ProgramTask](_.head).label("head") ++
    inputs.contramap[ProgramTask](_.inputs).label("inputs") ++
    Render.option(preamble).contramap[ProgramTask](_.preamble).label("preamble") ++
    Render.text.contramap[ProgramTask](_ => Submit).label("submit")

  /** The form of a task in the prompt: its text, as a `String` field shows a text (PROMPT_FORMS.md, 7.8, R3). */
  given InputType[ProgramTask] = InputType.text(render)
