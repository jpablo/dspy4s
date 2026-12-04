package dspy4s.harness.host

import dspy4s.core.prompt.{InputType, Render}
import dspy4s.harness.ProjectFiles

/** The task of a turn of a work session, as typed parts (docs/code-harness/PROMPT_PARTS.md, 4.1). `WorkTask.render`
  * gives its text and its outline (docs/signatures/PROMPT_FORMS.md). `WorkRuntime.taskParts` makes the parts.
  *
  * The policy input of a work session holds this value (docs/signatures/PROMPT_FORMS.md, 7.8), so a trace keeps its
  * structure. The places are texts, because the canonical schema of a record has no `Path`.
  */
enum WorkTask derives CanEqual:

  /** The task of the controller of the person with the home `home` (`Controller.task`). */
  case Control(home: String)

  /** The task of a chat turn of a work session in the folder `folder` (`WorkRuntime.chatTask`). `id` is the id of the
    * session (`SessionId.value`). `asks` is true when a rule of the guard of the session can ask, `shell` is the words
    * of its shell, `project` the files of the project, and `goal` the goal of the session with the rule of its owner.
    * `person` is true when the owner of the session is the person, who talks to it in the client. Then the task has the
    * manual of a work session (`Manual.forWork`).
    */
  case Chat(
      folder : String,
      id     : String,
      asks   : Boolean,
      shell  : String,
      project: Vector[ProjectFiles.Part],
      goal   : Option[WorkTask.Goal],
      person : Boolean
  )

object WorkTask:

  /** The goal of a session, and what the owner of the session waits for (`rule`). */
  final case class Goal(text: String, rule: GoalRule) derives CanEqual

  /** What the owner of a session with a goal waits for (8.5, 8.6), and so the rule that the task gives. */
  enum GoalRule derives CanEqual:

    /** A session of the person with no goal loop: no rule. */
    case Plain

    /** A session of the person in a goal loop: `WorkRuntime.LoopRule`. */
    case Loop

    /** A session of another session, which gets a report at the end of each turn. */
    case EachTurn

    /** A session of another session, which waits for no result now: the debt of the report is closed. */
    case NotNow

    /** A session of another session in a goal loop, which gets a report at the end of the loop. */
    case AfterLoop

  /** The text of each rule of the owner, or the empty text for `Plain`. */
  def ruleText(rule: GoalRule): String =
    rule match
      case GoalRule.Plain    => ""
      case GoalRule.Loop     => WorkRuntime.LoopRule
      case GoalRule.EachTurn =>
        "Another session started this session, and it gets a report at the end of each turn. When you complete " +
          "the work, write a cell that calls submit with the result as one String, for example " +
          "submit(\"The file has 42 lines.\"). A reply with no cell does not give the result to the other session."
      case GoalRule.NotNow =>
        "Another session started this session. It does not wait for a result now, so this turn gives it no " +
          "report. A step with no code ends the turn, and its text is the reply to the person."
      case GoalRule.AfterLoop =>
        "Another session started this session, and it gets a report when the goal loop of this session ends. " +
          s"${WorkRuntime.LoopRule} When you complete the goal, write a cell that calls submit with the result as one " +
          "String, for example submit(\"The file has 42 lines.\")."

  /** The goal, then the rule of its owner, each with its label. */
  val goal: Render[Goal] = Render.text.contramap[Goal](g => s"The goal of the session: ${g.text}").label("text") ++
    Render.text.contramap[Goal](g => ruleText(g.rule)).label("rule")

  /** The first line of a chat task: the folder, the id of the session, and `Controller.approvalRule` when a rule of the
    * guard can ask. In the live session 3e49e531, the model did not know the id of its session. It ran
    * `command("/status")` to find the id, and `/status` did not show it.
    */
  private val folderLine: Render[Chat] = Render.join(" ")(
    Render.text.contramap[Chat](c => s"The folder of the session: ${c.folder}.").label("folder"),
    Render.text.contramap[Chat](c => s"The id of the session: ${c.id}.").label("id"),
    Render.text.contramap[Chat](c => if c.asks then Controller.approvalRule else "").label("approval")
  )

  /** A chat task: the folder line, the shell, the files of the project, the manual for a session of the person, and the
    * goal. An empty part leaves no blank line. The words of the shell are never empty (`WorkRuntime.shellWords`). The
    * goal comes last, because `/goal set` can change it during an activation, and the parts before it stay in the
    * prompt cache.
    */
  private val chat: Render[Chat] = folderLine ++
    Render.text.contramap[Chat](_.shell).label("shell") ++
    ProjectFiles.render.contramap[Chat](_.project).label("project") ++
    Render.text.contramap[Chat](c => if c.person then Manual.forWork else "").label("commands") ++
    Render.option(goal).contramap[Chat](_.goal).label("goal")

  /** The task of the controller: the home with `Controller.approvalRule`, then `Manual.forController`. */
  private val control: Render[Control] = Render.join(" ")(
    Render.text.contramap[Control](c => s"The home of the person: ${c.home}.").label("home"),
    Render.text.contramap[Control](_ => Controller.approvalRule).label("approval")
  ) ++ Render.text.contramap[Control](_ => Manual.forController).label("commands")

  /** The text and the outline of a task. */
  val render: Render[WorkTask] = Render {
    case task: Control => control.render(task)
    case task: Chat    => chat.render(task)
  }

  /** The form of a task in the prompt: its text, as a `String` field shows a text (PROMPT_FORMS.md, 7.8, R3). */
  given InputType[WorkTask] = InputType.text(render)
