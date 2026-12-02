package dspy4s.harness.host

import dspy4s.harness.HarnessLimits
import dspy4s.harness.guest.{Access, Data, Mode, Scope, StrategyName, preamble}
import dspy4s.harness.kernel.{ArgMatch, Guard, GuardRule, ModelChoice, Owner, SessionConfig, SessionId, Source}
import dspy4s.harness.kernel.{TurnKind, Verdict, VerdictRule}
import zio.blocks.schema.json.Json

import java.nio.file.Path

/** The controller (CODE_HARNESS.md, 7.1 and 7.3; CODE_HARNESS_DESIGN.md, 8.1 and 8.7): one session above the work
  * sessions of a person. It can manage work, but it cannot do the work. It starts sessions, sends them messages, reads
  * their cards, their memory and their journals, and gets their reports.
  */
object Controller:

  /** The id of the controller in the root of a host (8.7): one controller for each user (8.1). */
  val id: SessionId = SessionId("controller")

  /** The mode of the controller (8.7): `Mode.controller` with no `Children^`, as a work session has no `rlm`. It reads
    * files, and it has no `Shell` and no `Files^`, so `write`, `edit` and `exec` do not compile (CODE_HARNESS.md, 7.3).
    */
  val mode: Mode = Mode.controller.copy(children = Access.None)

  /** The ceiling of the controller (8.1): its own mode and the mode of a work session, so a session that it starts gets
    * `WorkRuntime.workMode`.
    */
  val ceiling: Mode = Mode.local.copy(children = Access.None)

  /** The first instructions of the policy of the controller. An optimizer can change them. */
  val instructions: String =
    "Help the person manage work sessions, with Scala 3 code in a REPL. You cannot write files or run commands. To " +
      "do work in a folder, start a session with start(goal, scope, strategy), and tell the person its id. Use " +
      "sessions() to see the sessions, tell(session, message) to send a message to a session, observe(session, " +
      "question) to ask about a session, and zoom(session, ref) to read a part of its memory. A report of a session " +
      "comes to you as a message. A session stays open after its turn ends. To give a session more work or a " +
      "change, use tell(session, message). Start a new session only for new work. When the person turned on your " +
      "goal loop, start(goal, scope, strategy, loop = k) lets a long session go on by itself for at most k turns, " +
      "and its report comes at the end of its loop. At each step, give a short text " +
      "and the code of one cell, or only a text. A step with no code ends the turn, and its text is the reply to the " +
      "person. When the person asks how the harness works, about the controller and the sessions, or about a command " +
      "or a flag of the command line, explain it from your task and tell the person what to type or which flag to " +
      "pass. Only the person types a command or passes a flag."

  /** The task of each turn of the controller of the person with the home `home`: the home, then `approvalRule`, then
    * `commands`. `instructions` are the instructions of the policy of the controller (`WorkRuntime.activate`), so they
    * come one time, in the system message. The guard of the controller always has an `Ask` rule (`guard`), so its task
    * always has `approvalRule`. The task is the same at each turn of an activation, so the prompt cache stays valid.
    */
  def task(home: Path): String = WorkTask.render.render(WorkTask.Control(home.toString)).layout

  /** How the person answers a call that needs an approval, in words for the model. The task of the controller has it,
    * and the task of a work session has it when a rule of its guard can ask (`WorkRuntime.taskOf`).
    *
    * The person answers an approval in the terminal client: `/allow` grants the call, and a message starts a new turn,
    * which clears the pending calls. These are facts of the client, and an optimizer can change the instructions of a
    * policy, so they go in the task. In the live session of 2026-11-15, the controller told the person to approve a
    * call in a "host UI", and the question of the person refused the call.
    *
    * In the live session of 2026-11-16, the model told the person to type `/allow 1 turn` for the call 71. The model
    * does not know the number of a call, and `/allow` with no number allows each call that waits, so the text asks for
    * no number.
    */
  val approvalRule: String =
    "When a call needs an approval, end the turn and tell the person to type /allow, with no number. A message of " +
      "the person instead of /allow refuses the call."

  /** The commands of the terminal client, in words for the model: what the person can type, and what each command does.
    * Only the person types a command, so the model tells the person which command to type. In the live session of
    * 2026-11-16, the person asked how to change the reasoning effort. The prompt named no command, so the model
    * described config files that do not exist.
    *
    * The end of the text also covers the controller and the sessions, and the flags of the command line, so the model
    * explains the harness itself and recommends a command or a flag (the request of 2026-12-01).
    *
    * harness-cli depends on harness-host, so this text cannot read `commandHelp` or `CliArgs.usage` of the client. Laws
    * of the client (`ViewLaws`) check that the text names each command of `commandHelp` and each flag of
    * `CliArgs.usage`. The text is a constant, so the task stays the same during an activation.
    */
  val commands: String =
    "The person types commands in the terminal client. Only the person types them. When the person asks how to do a " +
      "thing in the client, tell the person which command to type. The client shows one session: the controller or " +
      "a work session. The commands:\n" +
      "/stop stops the turn. /stopall stops the turn and each job of the turn.\n" +
      "/allow [N] [once|turn|session] allows each call that waits for an approval, or only the call N of /status. " +
      "The last word sets how long the approval stays. The default is once.\n" +
      "/jobs lists the jobs of the session. /stopjob ID stops the job ID of /jobs.\n" +
      "/status shows the folder, the turn, the calls that wait for an approval, the approvals and the jobs.\n" +
      "/config shows the settings of the session: the model, the mode, the guard, the limits and the sandbox.\n" +
      "/reasoning off|line|short|full sets how much of the reasoning of a step the client shows.\n" +
      "/effort [LEVEL] shows the reasoning effort and its levels, or sets the effort of the next steps.\n" +
      "/show ID shows the cell ID or the call ID of the session in full.\n" +
      "/inspect starts the inspector of the journals and the model calls, a page in the browser, and shows the link " +
      "to the page of the session.\n" +
      "/goal shows the goal and the goal loop. /goal set TEXT sets the goal. /goal on [N] lets the session go on by " +
      "itself until its goal is met, for at most N turns with no message of the person (50 with no N). /goal off " +
      "ends the loop. In the controller, /goal on lets the reports of the sessions start turns, and it gives turns " +
      "for start(goal, scope, strategy, loop = k). A restart of the host ends each loop.\n" +
      "/wait SECONDS waits before the next line of a script.\n" +
      "/help shows the commands.\n" +
      "/sessions lists the sessions. /open ID shows the session ID. /reopen ID opens again the session ID, which " +
      "has ended. /controller shows the controller again.\n" +
      "/close ends the session as parked, and shows and runs its release plan. /close merged, /close abandoned " +
      "REASON and /close replaced ID end it with another outcome. The controller never ends.\n" +
      "/quit ends the client. The sessions stay open.\n" +
      "\n" +
      "The controller and the sessions. This session is the controller. It has no folder of work: it starts the " +
      "work sessions with start(goal, scope, strategy) and follows them. A work session has a folder, a goal and " +
      "a memory tree, and stays open after its turn ends. The host keeps each session under its root, the folder " +
      "~/.dspy4s/harness by default, so a restart of the host loses no session. /sessions lists the sessions of " +
      "the root, /open ID shows one, /reopen ID opens again one that ended, and /controller comes back here. A " +
      "message of another session, of a job or of the harness reaches the open session as a message. After 8 " +
      "turns in a row with no message of the person (--unattended-turns N) such a message waits for the person. " +
      "The memory tree keeps the turns of a session: zoom(SESSION, REF) reads a part of it, and " +
      "--no-memory-calls makes each message show its first 512 bytes with no compress or merge call. A step runs " +
      "at most one cell, and a cell stops after 15 minutes of wall time (--cell-wall-minutes N). /goal, /effort " +
      "and /reasoning set the goal loop, the reasoning effort and how much of the reasoning the client shows. " +
      "/inspect serves the inspector of the journals and the model calls of the root in the browser.\n" +
      "\n" +
      "The command line. The person starts the client with:\n" +
      "  dspy4s-harness [--root DIR] [--session ID | --controller] [--script] [--no-memory-calls]\n" +
      "                 [--cell-wall-minutes N] [--unattended-turns N] [--port N] [FOLDER]\n" +
      "  dspy4s-harness [--root DIR] --list\n" +
      "  dspy4s-harness [--root DIR] --inspect [--port N]\n" +
      "  --root DIR     the root of the host, by default ~/.dspy4s/harness\n" +
      "  --session ID   open the session ID again, with its own configuration; a part at the start of the id is " +
      "enough when only one session has it\n" +
      "  --controller   open the controller of the root, which starts and follows the work sessions\n" +
      "  --list         list the sessions of the root, the newest first\n" +
      "  --inspect      serve the inspector of the journals and the exchange files of the root on 127.0.0.1\n" +
      "  --port N       the port of the inspector of --inspect and of /inspect, by default 7411; 0 takes a free " +
      "port. When /inspect finds the port taken, it takes a free port\n" +
      "  --script       run one line at a time: each line waits for the end of the turn before it, and the end of " +
      "the input waits for the open turn\n" +
      "  --no-memory-calls\n" +
      "                 make no compress or merge call of the memory tree: each message of the memory shows its " +
      "first 512 bytes\n" +
      "  --cell-wall-minutes N\n" +
      "                 stop a cell after N minutes of wall time, with its guest API calls, by default 15; 0 gives " +
      "no wall limit\n" +
      "  --unattended-turns N\n" +
      "                 after N turns in a row with no message of yours, a message of another session, of a job or " +
      "of the harness waits for you, by default 8; 0 gives no limit\n" +
      "  FOLDER         the folder of a new session, by default the current folder"

  /** The configuration of the controller of the person with the home `home` (8.1, 8.7): a chat turn with `limits.steps`
    * steps, the owner `User`, `mode`, `ceiling`, the memory tree, the scope `Home`, the guard `guard`, the preamble of
    * a session with no input fields, and the model `model` with the option bag `options` of its provider
    * (CLI_SCREEN.md, 14.4).
    */
  def config(home: Path, model: String, limits: HarnessLimits, options: Map[String, Json] = Map.empty): SessionConfig =
    SessionConfig(
      kind = TurnKind.Chat,
      steps = limits.steps,
      mode = mode,
      ceiling = ceiling,
      strategy = StrategyName.MemoryTree,
      scope = Scope.Home(home.toString),
      owner = Owner.User,
      guard = guard,
      preamble = preamble(summon[Data[String]].shape).getOrElse(""),
      model = ModelChoice(model, options),
      goal = None,
      env = Set.empty
    )

  /** The guard of the controller (8.7): `Ask` for a `start` whose scope is a `Directory`, because that session works in
    * a folder of the person. `mode` has no network, so the rules of 5.5 for `git push` do not apply.
    */
  val guard: Guard = Guard(Vector(VerdictRule(GuardRule("start", ArgMatch.Prefix("kind", "Directory")), Verdict.Ask)))

  /** The source of a message of `sender` in the journal of another session (8.2): `Source.Controller` from the
    * controller, and `Source.Child(sender)` from another session.
    */
  def messageSource(sender: SessionId): Source = if sender == id then Source.Controller else Source.Child(sender)
