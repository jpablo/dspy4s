package dspy4s.harness.host

import dspy4s.harness.{HarnessLimits, HarnessManual}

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
  * (`ViewLaws`) checks that the manual names each command of `commandHelp`. The client prints `usage` after an argument
  * that is not right, for example `--help`, so the manual holds the same text.
  */
object Manual:

  /** The port of the inspector when `--port` does not give one (9.2, choice 3). `Inspector.DefaultPort` is this port,
    * and `usage` names it.
    */
  val InspectorPort: Int = 7411

  /** The usage text of the command line. The client prints it after an error of the arguments (`CliArgs.usage`), also
    * for `--help`, which is not a flag of the client.
    */
  val usage
      : String = "Usage: dspy4s-harness [--root DIR] [--session ID | --controller | --resume [--all]] [--script]\n" +
    "                      [--model NAME] [--strategy NAME] [--no-memory-calls] [--cell-wall-minutes N]\n" +
    "                      [--unattended-turns N] [--context-tokens N] [--no-inspect] [--port N]\n" +
    "                      [--host-exec] [FOLDER]\n" +
    "       dspy4s-harness [--root DIR] --list [--all] [FOLDER]\n" +
    "       dspy4s-harness [--root DIR] --inspect [--port N]\n" +
    "  --root DIR     the root of the host, by default ~/.dspy4s/harness\n" +
    "  --session ID   open the session ID again, with its own configuration. A part at the start of the id is\n" +
    "                 enough when only one session has it\n" +
    "  --controller   open the controller of the root, which starts and follows the work sessions\n" +
    "  --resume       pick a session of the folder in a list, and open it. Type to search, and Ctrl+A shows\n" +
    "                 each folder\n" +
    "  --list         list the sessions of the folder with a message, the newest first\n" +
    "  --all          with --list, list each session of the root by folder; with --resume, start with each folder\n" +
    "  --inspect      serve the inspector of the journals and the exchange files of the root on 127.0.0.1\n" +
    "  --no-inspect   turn off automatic inspector startup for this root. /inspect on turns it on again\n" +
    "  --host-exec    let the selected work session request host commands for this launch. Use /allow for\n" +
    "                 one pending call or /allow N once to approve by number\n" +
    s"  --port N       the port of the inspector of --inspect and of /inspect, by default $InspectorPort; 0 takes a\n" +
    "                 free port. When /inspect finds the port taken, it takes a free port\n" +
    "  --model NAME   the model of a new session for this run: a full name PROVIDER/MODEL or the id of an\n" +
    "                 enabled model. With --session or --resume, the client sends /model NAME after the open\n" +
    "  --strategy NAME\n" +
    "                 the context strategy of a new session for this run: Window, PrefixSummary or\n" +
    "                 MemoryTree. With --session or --resume, the client sends /strategy NAME after the open\n" +
    "  --script       run one line at a time: each line waits for the end of the turn before it, and the end of\n" +
    "                 the input waits for the open turn\n" +
    "  --no-memory-calls\n" +
    "                 make no summary call of the memory tree or of the prefix summary: each message of the\n" +
    "                 memory shows its first 512 bytes, and the prefix summary keeps no summary. It applies to\n" +
    "                 each session of the host, also to a session that opens again\n" +
    "  --cell-wall-minutes N\n" +
    "                 stop a cell after N minutes of wall time, with its guest API calls, by default 15; 0 gives\n" +
    "                 no wall limit. It applies to each session of the host, also to a session that opens again\n" +
    "  --unattended-turns N\n" +
    "                 after N turns in a row with no message of yours, a message of another session, of a job or\n" +
    "                 of the harness waits for you, by default 8; 0 gives no limit. It applies to each session of\n" +
    "                 the host, also to a session that opens again\n" +
    "  --context-tokens N\n" +
    "                 the most tokens of a request to the model, by default 100000; the newest turns that fit come\n" +
    "                 in full. 0 keeps no turn in full. It applies to each session of the host\n" +
    "  FOLDER         the folder of a new session, and of --list and --resume, by default the current folder"

  /** What the model does with the manual. */
  val Lead: String =
    "The manual of the harness. When the person asks how the harness works, what makes it different, its limits, its " +
      "setup, the controller and the sessions, or a command or a flag of the client, explain it from this manual, and " +
      "tell the person what to type or which flag to pass. A cell can run some commands of the client with " +
      "command(line) (the commands below), and the person types each other command and passes each flag."

  /** The core of the manual (the request of 2026-12-02): what the harness is, what makes it different from other agent
    * harnesses, its words, its limits and its setup. The full manual is in the pages that a cell reads with
    * `manual(topic)` (`Pages`). The step limit comes from `HarnessLimits`, so the text stays true.
    */
  val Core
      : String = "The harness. This harness is an agent for software work, and a part of the dspy4s repository. It is " +
    "pre-release: the person builds it from the source with sbt, and runs it on JDK 21.\n" +
    "What makes it different. Many agent harnesses give the model a list of tools, and each tool call is one step. " +
    "Here the model acts only through Scala 3 code: at each step it writes one cell, and a REPL runs the cell " +
    "against a typed API. One cell can do the work of many tool calls, and its values stay in the REPL, outside " +
    "the context of the model. Three levels limit what a session can do: the mode of the session decides which " +
    "calls compile (capture checking and safe mode), a guard can make a call wait for the approval of the person, " +
    "and an OS sandbox limits ordinary shell commands. A session is a journal: each message, step, cell and call is an entry " +
    "in a SQLite file, so a session stays after the client ends, and the inspector shows all of it. The model sees " +
    "a view of the journal (the last steps, or a memory tree of summaries), and zoom(ref) gets a detail back. All " +
    "work is a session: the controller starts work sessions and gets their reports. Each call to the model is a " +
    "dspy4s Predict call, so the optimizers of dspy4s can tune the prompts of the harness.\n" +
    "The words. A turn starts with a message (of the person, of another session, of a job or of the harness) and " +
    s"ends with a reply. A step is one call to the model, with the code of one cell or only a text. A turn has at " +
    s"most ${HarnessLimits().steps} steps by default, and then the model gets one more call, which must reply. A job " +
    "is a command that continues after its cell. The store keeps values that survive a restart of the host, and " +
    "the values of the REPL do not survive it. The root, ~/.dspy4s/harness by default, holds the journals " +
    "(sessions/<id>.db) and the HTTP exchanges with the model (sessions/<id>.http.jsonl).\n" +
    "The limits. A sandboxed command of a work session has no network, apart from the open mode, which reaches the internet. " +
    "The sandbox closes 127.0.0.1, so a test run that forks a JVM, as sbt does, fails there. The rules of " +
    "the shell in the task give the network of this session. A command writes only in the folder of the session " +
    "and in TMPDIR. On " +
    "Linux, a command can make no UNIX socket. The part \"index/Not built yet\" lists the parts of the design that " +
    "the code does not have yet. With --host-exec, hostExec can ask the person to run a command outside the sandbox " +
    "under their account. Each host command needs a one-time approval.\n" +
    "The setup. The client reads the model, the endpoint and the key when it starts, from ~/.dspy4s/harness/.env " +
    "and from its environment: OPENAI_BASE_URL, OPENAI_API_KEY, DSPY_MODEL and some DSPY_ options. To use another " +
    "model, the person changes the file and starts the client again (the part \"first-run/The model variables\")."

  /** The pages of the full manual, and how the model reads one. */
  val Pages: String =
    val pages = HarnessManual.pages.map(page => s"${page.name}: ${page.title}").mkString("; ")
    "The full manual. When the person asks a question that this manual does not answer, read the part of the manual " +
      "that answers it first, with a cell, and answer from it. manual() gives the list of the pages and their parts, " +
      "manual(\"memory\") gives the start of a page and its parts, and println(manual(\"sessions/Scopes\")) prints " +
      "one part. The end of a long part names its next piece, for example manual(\"sessions/Scopes#2\"). The pages: " +
      s"$pages."

  /** The commands of the client, in words for the model: what the person can type, and what each command does. In the
    * live session of 2026-11-16, the person asked how to change the reasoning effort. The prompt named no command, so
    * the model described config files that do not exist.
    */
  val Commands: String =
    "The person types commands in the terminal client. When the person asks how to do a thing in the client, tell " +
      "the person which command to type. The client shows one session: the controller or a work session. The " +
      "commands:\n" +
      "/stop stops the turn. /stopall stops the turn and each job of the turn.\n" +
      "/allow [N] [once|turn|session] approves call N from /status. The default lifetime is once. When only " +
      "ordinary calls wait, /allow approves each call. If a host command is the only pending call, /allow approves " +
      "it once. If several calls wait and include a host command, /allow opens a picker in the interactive terminal. " +
      "The person can also approve one call by number. Each host approval permits one run.\n" +
      "/jobs lists the jobs of the session. /stopjob ID stops the job ID of /jobs.\n" +
      "/status shows the id of the session, the folder, the turn, the calls that wait for an approval, the approvals " +
      "and the jobs.\n" +
      "/config shows the settings of the session: the model, the mode, the guard, the limits and the sandbox.\n" +
      "/reasoning [LEVEL] shows the reasoning effort and its levels, or sets the reasoning effort of the next " +
      "steps.\n" +
      "/reasoning-display [off|line|short|full] shows or sets how much of the reasoning of a step the client shows. " +
      "It changes only the screen, not the model.\n" +
      "/show ID shows the cell ID or the call ID of the session in full.\n" +
      "/model shows the model of the session and the enabled models. /model NAME changes the model of the next steps " +
      "of the session. NAME is a full name PROVIDER/MODEL, or a model id that only one enabled model has.\n" +
      "/strategy shows the context strategy of the session and what each strategy keeps. /strategy NAME changes " +
      "the context strategy of the next steps: Window, PrefixSummary or MemoryTree.\n" +
      "/models lists the enabled models of each provider, and /models --all each known model with its state. " +
      "/models enable NAME... and /models disable NAME... change which models the person can pick. /models add " +
      "PROVIDER ID adds a model that the endpoint does not list. /models refresh [PROVIDER] reads the list of models " +
      "of the endpoint. /models default NAME sets the model of a new session.\n" +
      "/providers lists the providers: the endpoints of the models, with their URL. It never shows a key. Only the " +
      "person changes a provider: /providers add NAME URL, /providers key NAME, /providers url NAME URL, /providers " +
      "header NAME HEADER, /providers enable NAME, /providers disable NAME, /providers remove NAME and /providers " +
      "import.\n" +
      "/inspect or /inspect on starts the inspector, shows the session link and saves the choice for this root. " +
      "The next client starts the inspector automatically. /inspect off or --no-inspect turns off automatic startup.\n" +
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
      "/quit ends the client. The sessions stay open.\n" +
      "A cell runs some of these commands with command(line), and gets the text that the client shows. /status, " +
      "/config, /jobs, /reasoning, /goal, /model, /strategy, /models, /models --all and /providers show a state at " +
      "once, for example println(command(\"/status\")). /reasoning LEVEL, /goal set TEXT, /goal off, " +
      "/inspect [on|off], /model NAME, /strategy NAME and " +
      "/models with a word change something, so the call waits for the approval of the person: end the turn, and ask " +
      "the person to type /allow. The client checks a change first, so a change with an error, for example a name " +
      "that no provider knows, fails at once with the error, and the person does not approve it. Only the person " +
      "types the other commands, for example /allow, /goal on, /close, /stop and each /providers line with a word."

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
    s"The controller and the sessions. $kind A work session has a folder and a context strategy, it can have a goal, " +
      "and it stays open after its turn ends. The host keeps each session under its root, so a restart of the host " +
      "loses no session. --session ID opens a session again, and --list lists the sessions of the root. A message " +
      "of another session, of a job or of the harness reaches the open session as a message. After some turns in a " +
      "row with no message of the person (--unattended-turns N), such a message waits for the person. The context " +
      "strategy keeps the turns of a session, and /strategy NAME changes it. A step runs at most one cell, and a cell stops after a wall time " +
      "(--cell-wall-minutes N). /goal, /reasoning and /reasoning-display set the goal loop, the reasoning effort and how much " +
      "of the reasoning the client shows."

  /** The ways to start the client: a command line and what it does. In a live check of 2026-12-02, the controller read
    * the usage text and told the person to run `--controller --session ID`, which the client refuses. A law of the
    * client (`ViewLaws`) checks that each command line here parses.
    */
  val Ways: Vector[(String, String)] = Vector(
    "dspy4s-harness FOLDER"       -> "starts a new work session in the folder (the current folder with no FOLDER)",
    "dspy4s-harness --session ID" -> "opens the earlier session ID again",
    "dspy4s-harness --controller" -> "opens the controller",
    "dspy4s-harness --resume"     ->
      "shows a list of the sessions of the folder, and opens the session that the person picks",
    "dspy4s-harness --list"       -> "lists the sessions of the folder",
    "dspy4s-harness --list --all" -> "lists each session of the root by folder",
    "dspy4s-harness --inspect"    -> "serves the inspector"
  )

  /** The ways to start the client and the help text, in the manual. */
  val CommandLine: String =
    val ways = Ways.map((line, does) => s"$line $does").mkString("; ")
    s"The command line. The person starts the client in one of these ways: $ways. Each way takes --root DIR, and " +
      "the flags of the usage below. --session, --controller and --resume do not go together. --list takes only " +
      "--root, --all and a folder, and --inspect takes only --root and --port. The client has no --help flag: for an " +
      "argument that is not right, for example --help, it prints an error and this text, and it ends with the exit " +
      s"code 2:\n$usage"

  /** The manual of the controller. */
  val forController: String = text(controller = true)

  /** The manual of a work session of the person. */
  val forWork: String = text(controller = false)

  private def text(controller: Boolean): String =
    Vector(s"$Lead\n$Core", Commands, sessions(controller), CommandLine, Pages).mkString("\n\n")
