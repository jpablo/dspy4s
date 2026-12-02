package dspy4s.harness.host

/** The manual of the terminal client, in the task of each session that the person talks to: the controller, and a work
  * session of the person (the request of 2026-12-01, session 824430d9). It gives the commands, how the controller and
  * the work sessions work, and the help text of the command line. So the model explains the harness, and tells the
  * person what to type or which flag to pass. Only the person types a command or passes a flag.
  *
  * These are facts of the client, and an optimizer can change the instructions of a policy, so the manual goes in the
  * task, as `Controller.approvalRule` does. Each text is a constant, so the task stays the same during an activation,
  * and the prompt cache stays valid. A session of another session gets no manual: the person does not talk to it, and
  * each of its calls would pay for the text.
  *
  * harness-cli depends on harness-host, so the manual cannot read `commandHelp` of the client. A law of the client
  * (`ViewLaws`) checks that the manual names each command of `commandHelp`. The client prints `usage` for `--help`, so
  * the manual holds the same help text.
  */
object Manual:

  /** The port of the inspector when `--port` does not give one (9.2, choice 3). `Inspector.DefaultPort` is this port,
    * and `usage` names it.
    */
  val InspectorPort: Int = 7411

  /** The help text of the command line. The client prints it for `--help` and for an error of the arguments
    * (`CliArgs.usage`).
    */
  val usage
      : String = "Usage: dspy4s-harness [--root DIR] [--session ID | --controller] [--script] [--no-memory-calls]\n" +
    "                      [--cell-wall-minutes N] [--unattended-turns N] [--port N] [FOLDER]\n" +
    "       dspy4s-harness [--root DIR] --list\n" +
    "       dspy4s-harness [--root DIR] --inspect [--port N]\n" +
    "  --root DIR     the root of the host, by default ~/.dspy4s/harness\n" +
    "  --session ID   open the session ID again, with its own configuration. A part at the start of the id is\n" +
    "                 enough when only one session has it\n" +
    "  --controller   open the controller of the root, which starts and follows the work sessions\n" +
    "  --list         list the sessions of the root, the newest first\n" +
    "  --inspect      serve the inspector of the journals and the exchange files of the root on 127.0.0.1\n" +
    s"  --port N       the port of the inspector of --inspect and of /inspect, by default $InspectorPort; 0 takes a\n" +
    "                 free port. When /inspect finds the port taken, it takes a free port\n" +
    "  --script       run one line at a time: each line waits for the end of the turn before it, and the end of\n" +
    "                 the input waits for the open turn\n" +
    "  --no-memory-calls\n" +
    "                 make no compress or merge call of the memory tree: each message of the memory shows its\n" +
    "                 first 512 bytes. It applies to each session of the host, also to a session that opens again\n" +
    "  --cell-wall-minutes N\n" +
    "                 stop a cell after N minutes of wall time, with its guest API calls, by default 15; 0 gives\n" +
    "                 no wall limit. It applies to each session of the host, also to a session that opens again\n" +
    "  --unattended-turns N\n" +
    "                 after N turns in a row with no message of yours, a message of another session, of a job or\n" +
    "                 of the harness waits for you, by default 8; 0 gives no limit. It applies to each session of\n" +
    "                 the host, also to a session that opens again\n" +
    "  FOLDER         the folder of a new session, by default the current folder"

  /** What the model does with the manual. */
  val Lead: String =
    "The manual of the client. When the person asks how the harness works, about the controller and the sessions, " +
      "or about a command or a flag of the command line, explain it from this manual, and tell the person what to " +
      "type or which flag to pass. Only the person types a command or passes a flag."

  /** The commands of the client, in words for the model: what the person can type, and what each command does. In the
    * live session of 2026-11-16, the person asked how to change the reasoning effort. The prompt named no command, so
    * the model described config files that do not exist.
    */
  val Commands: String =
    "The person types commands in the terminal client. When the person asks how to do a thing in the client, tell " +
      "the person which command to type. The client shows one session: the controller or a work session. The " +
      "commands:\n" +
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
      "has ended. /controller shows the controller again. These four commands work only when the person started " +
      "the client with --controller.\n" +
      "/close ends the session as parked. With --controller, it also shows and runs the release plan of the " +
      "session. /close merged, /close abandoned REASON and /close replaced ID end it with another outcome. The " +
      "controller never ends.\n" +
      "/quit ends the client. The sessions stay open."

  /** How the controller and the work sessions work. The first sentences tell the model which kind of session it is: the
    * controller when `controller` is true, and else a work session.
    */
  def sessions(controller: Boolean): String =
    val kind =
      if controller then
        "This session is the controller. It has no folder of work: it starts the work sessions with " +
          "start(goal, scope, strategy) and follows them."
      else
        "This session is a work session: it does the work in its folder. The controller is a session with no folder " +
          "of work: it starts work sessions and follows them. The person opens it with --controller, or with " +
          "/controller when the client started with --controller."
    s"The controller and the sessions. $kind A work session has a folder and a memory tree, it can have a goal, " +
      "and it stays open after its turn ends. The host keeps each session under its root, so a restart of the host " +
      "loses no session. --session ID opens a session again, and --list lists the sessions of the root. A message " +
      "of another session, of a job or of the harness reaches the open session as a message. After some turns in a " +
      "row with no message of the person (--unattended-turns N), such a message waits for the person. The memory " +
      "tree keeps the turns of a session. A step runs at most one cell, and a cell stops after a wall time " +
      "(--cell-wall-minutes N). /goal, /effort and /reasoning set the goal loop, the reasoning effort and how much " +
      "of the reasoning the client shows."

  /** The ways to start the client: a command line and what it does. In a live check of 2026-12-02, the controller read
    * the usage text and told the person to run `--controller --session ID`, which the client refuses. A law of the
    * client (`ViewLaws`) checks that each command line here parses.
    */
  val Ways: Vector[(String, String)] = Vector(
    "dspy4s-harness FOLDER"       -> "starts a new work session in the folder (the current folder with no FOLDER)",
    "dspy4s-harness --session ID" -> "opens the earlier session ID again",
    "dspy4s-harness --controller" -> "opens the controller",
    "dspy4s-harness --list"       -> "lists the sessions",
    "dspy4s-harness --inspect"    -> "serves the inspector"
  )

  /** The ways to start the client and the help text, in the manual. */
  val CommandLine: String =
    val ways = Ways.map((line, does) => s"$line $does").mkString("; ")
    s"The command line. The person starts the client in one of these ways: $ways. Each way takes --root DIR, and " +
      "the flags of the usage below. --session and --controller do not go together. --list needs no other flag " +
      "apart from --root, and --inspect takes only --root and --port. The client prints this text for " +
      s"dspy4s-harness --help:\n$usage"

  /** The manual of the controller. */
  val forController: String = text(controller = true)

  /** The manual of a work session of the person. */
  val forWork: String = text(controller = false)

  private def text(controller: Boolean): String =
    Vector(s"$Lead\n$Commands", sessions(controller), CommandLine).mkString("\n\n")
